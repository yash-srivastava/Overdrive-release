'use strict';

// Run with node app/src/test/js/clip_playback_harness.js
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = fs.readFileSync(path.resolve(__dirname, '../../main/assets/web/shared/clip-playback.js'), 'utf8');
const id = 'a'.repeat(32);
const file = { id, videoUrl: '/video/id/' + id, size: 40000000, mp4Mtime: 700, type: 'sentry' };
const playlist = '/hls/id/' + id + '/40000000-700/main.m3u8';
const flush = () => new Promise(resolve => setImmediate(resolve));

function create({ native = true, mse = !native, media = file } = {}) {
    const timers = new Map(), elements = {};
    const context = {
        BYD: { i18n: { t: key => key } },
        document: {
            getElementById: name => elements[name] ||= { hidden: true, removeAttribute(key) { delete this[key]; } },
            createElement: () => ({}), head: { appendChild(script) { context.script = script; } }
        },
        setTimeout(fn, delay) { timers.set(fn, delay); return fn; },
        clearTimeout(fn) { timers.delete(fn); }
    };
    if (mse) context.MediaSource = class {};
    context.window = context;
    vm.runInNewContext(source, context);
    const video = Object.assign(new EventTarget(), {
        readyState: 0, paused: true, playbackRate: 1, muted: true, duration: 120, currentTime: 0,
        removeAttribute(name) { delete this[name]; },
        canPlayType: () => native ? 'maybe' : '',
        load() { this.paused = true; this.readyState = 0; },
        play() { this.paused = false; return Promise.resolve(); }
    });
    const stream = context.BYD.clipPlayback.watch(video, media, 'blob:poster');
    video.src = media.videoUrl;
    stream.play();
    function tick(ms) {
        for (const [fn, delay] of Array.from(timers)) {
            if (ms !== delay) continue;
            timers.delete(fn);
            fn();
        }
    }
    return { video, stream, context, elements, timers, tick };
}

async function test() {
    {
        const { video, stream, elements, timers, tick } = create();
        assert.equal(video.src, file.videoUrl);
        assert.equal(video.poster, 'blob:poster');
        video.readyState = 1;
        video.dispatchEvent(new Event('loadedmetadata'));
        tick(3000);
        assert.equal(video.currentTime, 0);
        assert.equal(video.src, file.videoUrl);
        video.readyState = 2;
        video.dispatchEvent(new Event('loadeddata'));
        assert(elements.clipStatus.hidden);
        assert(!video.poster);
        video.seeking = true;
        video.dispatchEvent(new Event('waiting'));
        assert(elements.clipStatus.hidden);
        video.seeking = false;
        video.dispatchEvent(new Event('waiting'));
        assert.equal(elements.clipMessage.textContent, 'events.clip_buffering');
        video.dispatchEvent(new Event('playing'));
        assert(elements.clipStatus.hidden);
        stream.destroy();
        assert(!video.src);
        assert.equal(timers.size, 0);
    }
    {
        const { video, tick, stream, elements } = create();
        video.playbackRate = 1.5;
        tick(3000);
        assert.equal(video.src, playlist);
        video.dispatchEvent(new Event('error'));
        assert.equal(video.src, file.videoUrl);
        video.dispatchEvent(new Event('error'));
        tick(3000);
        assert(!elements.clipRetry.hidden);
        assert.equal(video.src, file.videoUrl);
        video.currentTime = 3;
        elements.clipRetry.onclick({ stopPropagation() {} });
        video.dispatchEvent(new Event('loadedmetadata'));
        assert.equal(video.currentTime, 3);
        assert.equal(video.playbackRate, 1.5);
        assert(video.muted);
        stream.destroy();
    }
    for (const action of ['resume', 'close', 'metadata']) {
        const { video, tick, stream } = create();
        video.paused = true;
        tick(3000);
        assert.equal(video.src, file.videoUrl);
        if (action === 'close') stream.destroy();
        if (action === 'metadata') video.dispatchEvent(new Event('loadedmetadata'));
        video.paused = false;
        video.dispatchEvent(new Event('play'));
        assert.equal(video.src, action === 'resume' ? playlist : action === 'close' ? undefined : file.videoUrl);
        stream.destroy();
    }
    // Android can report "maybe" for native HLS even when MediaSource works.
    for (const pauseDuringLoad of [false, true]) {
        const { context, video, tick, stream } = create({ mse: true });
        const sources = [];
        tick(3000);
        assert(context.script);
        video.paused = pauseDuringLoad;
        context.Hls = class {
            static isSupported() { return true; }
            on() {}
            attachMedia(element) { assert.equal(element, video); }
            loadSource(url) { sources.push(url); }
            destroy() {}
        };
        context.Hls.Events = { ERROR: 'error' };
        context.script.onload();
        await flush();
        if (pauseDuringLoad) {
            assert.deepEqual(sources, []);
            video.paused = false;
            video.dispatchEvent(new Event('play'));
            await flush();
        }
        assert.deepEqual(sources, [playlist]);
        stream.destroy();
    }
    for (const action of ['close', 'pause', 'metadata']) {
        const { context, video, tick, stream } = create({ native: false });
        tick(3000);
        if (action === 'close') stream.destroy();
        if (action === 'pause') video.paused = true;
        if (action === 'metadata') video.readyState = 1;
        context.Hls = { isSupported() { assert.fail('obsolete fallback started'); } };
        context.script.onload();
        await flush();
        assert.equal(video.src, action === 'close' ? undefined : file.videoUrl);
    }
    {
        const { video, stream, tick } = create({ media: { videoUrl: '/video/old.mp4' } });
        tick(3000);
        assert.equal(video.src, '/video/old.mp4');
        stream.destroy();
    }
    console.log('clip_playback_harness: segmented playback, cancellation and retry passed');
}
test().catch(error => { console.error(error); process.exitCode = 1; });
