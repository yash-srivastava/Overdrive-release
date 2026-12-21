'use strict';

// Run with node app/src/test/js/events_scrub_preview_harness.js
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = fs.readFileSync(path.resolve(__dirname, '../../main/assets/web/shared/events.js'), 'utf8');
const id = 'a'.repeat(32);
const file = { id, videoUrl: '/video/id/' + id, size: 40000000, mp4Mtime: 700, type: 'sentry' };
const flush = () => new Promise(resolve => setImmediate(resolve));

async function test() {
    const timers = new Map(), requests = [], blobs = new Set();
    const image = { hidden: true, removeAttribute(key) { delete this[key]; } };
    const context = {
        BYD: {}, AbortController,
        document: { getElementById: name => name === 'clipFrame' ? image : null },
        URL: {
            createObjectURL() { blobs.add('blob:frame'); return 'blob:frame'; },
            revokeObjectURL(url) { assert(blobs.delete(url)); }
        },
        fetch(url, opts) {
            return new Promise(resolve => requests.push({ url, opts, resolve }));
        },
        setTimeout(fn, delay) { timers.set(fn, delay); return fn; },
        clearTimeout(fn) { timers.delete(fn); }
    };
    context.window = context;
    vm.runInNewContext(source, context);
    const events = context.BYD.events;
    assert.equal(events._createScrubPreview({ id }), null);
    const frames = events._createScrubPreview(file);
    function tick() {
        for (const [fn, delay] of timers) {
            assert.equal(delay, 160);
            timers.delete(fn);
            fn();
        }
    }
    frames.preview(1.1);
    frames.preview(3.2);
    tick();
    assert.equal(requests.length, 1);
    assert.equal(requests[0].url, '/api/timeline/frame?id=' + id + '&fp=40000000-700&at=3000&w=480');
    frames.preview(3.4);
    assert.equal(timers.size, 0);
    frames.preview(8);
    assert(requests[0].opts.signal.aborted);
    tick();
    const ok = { status: 200, blob: async () => ({ size: 5 }) };
    requests[0].resolve(ok);
    await flush();
    assert(image.hidden);
    requests[1].resolve(ok);
    await flush();
    assert(!image.hidden);
    frames.clear();
    assert(image.hidden);
    assert.equal(blobs.size, 0);
    frames.preview(10);
    frames.clear();
    tick();
    assert.equal(requests.length, 2);
    console.log('events_scrub_preview_harness: cancellation and preview cleanup passed');
}
test().catch(error => { console.error(error); process.exitCode = 1; });
