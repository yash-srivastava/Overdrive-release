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
    const timers = new Map(), requests = [], blobs = new Set(), pending = [];
    let strength = 0, serial = 0;
    const image = { hidden: true, removeAttribute(key) { delete this[key]; } };
    const element = () => Object.assign(new EventTarget(), {
        style: {}, classList: { add() {}, remove() {} },
        getBoundingClientRect: () => ({ left: 0, width: 100 })
    });
    const ids = { clipFrame: image, timelineScrubber: element(), timelinePlayhead: element(),
        videoPlayPauseBtn: element(), videoMuteBtn: element(), videoCurTime: element() };
    const context = {
        BYD: { LensDewarp: { fetchRectifyStrength: async () => strength } },
        AbortController, PointerEvent: class {},
        Image: class { set src(url) { pending.push(this); } },
        document: Object.assign(element(), {
            getElementById: name => ids[name] || null, querySelector: () => null
        }),
        URL: {
            createObjectURL() { const url = 'blob:' + ++serial; blobs.add(url); return url; },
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
    async function tick() {
        for (const [fn, delay] of timers) {
            assert.equal(delay, 160);
            timers.delete(fn);
            fn();
        }
        await flush();
    }
    frames.preview(1.1);
    frames.preview(3.2);
    await tick();
    assert.equal(requests.length, 1);
    assert.equal(requests[0].url, '/api/timeline/frame?id=' + id + '&fp=40000000-700&at=3000&w=480&ls=0');
    frames.preview(3.4);
    assert.equal(timers.size, 0);
    frames.preview(8);
    assert(requests[0].opts.signal.aborted);
    await tick();
    const ok = { status: 200, blob: async () => ({ size: 5 }) };
    requests[0].resolve(ok);
    await flush();
    assert(image.hidden);
    requests[1].resolve(ok);
    await flush();
    pending.shift().onload();
    assert(!image.hidden);
    frames.clear();
    assert(image.hidden);
    assert.equal(blobs.size, 0);
    frames.preview(10);
    frames.clear();
    await tick();
    assert.equal(requests.length, 2);

    // Exercise the real transport across delayed image loads and overlapping seeks.
    const video = Object.assign(element(), { duration: 100, currentTime: 0, paused: true });
    events._activeRecording = file;
    events.bindTransport(video);
    function drag(type, clientX) {
        ids.timelineScrubber.dispatchEvent(Object.assign(new Event(type), { clientX, pointerId: 1 }));
    }
    async function respond() {
        await tick();
        requests.at(-1).resolve(ok);
        await flush();
        return pending.shift();
    }
    strength = 42;
    drag('pointerdown', 3);
    (await respond()).onload();
    assert(requests.at(-1).url.endsWith('&ls=42'));
    const first = image.src;
    drag('pointermove', 8);
    assert(!image.hidden);
    const next = await respond();
    assert.equal(image.src, first);
    next.onload();
    assert(!blobs.has(first));
    assert.equal(video.currentTime, 0);
    video.seeking = true;
    drag('pointerup', 8);
    assert.equal(video.currentTime, 8);
    assert(!image.hidden);

    drag('pointerdown', 25);
    video.seeking = false;
    video.dispatchEvent(new Event('seeked'));
    assert(!image.hidden);
    const late = await respond();
    video.seeking = true;
    drag('pointerup', 25);
    late.onload();
    assert(!image.hidden);
    assert.equal(blobs.size, 1);
    video.seeking = false;
    video.dispatchEvent(new Event('seeked'));
    assert(image.hidden);
    assert.equal(blobs.size, 0);
    drag('pointerdown', 30);
    (await respond()).onload();
    drag('pointercancel', 30);
    assert(image.hidden);
    assert.equal(video.currentTime, 25);
    events.unbindTransport();
    assert.equal(blobs.size, 0);
    console.log('events_scrub_preview_harness: preview handoff, lens strength and cleanup passed');
}
test().catch(error => { console.error(error); process.exitCode = 1; });
