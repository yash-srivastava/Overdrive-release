'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const web = path.resolve(__dirname, '../../main/assets/web');
const source = fs.readFileSync(path.join(web, 'shared/events.js'), 'utf8');
const flush = () => new Promise(resolve => setImmediate(resolve));

function setup(saved, parking = false) {
    const requests = [], timers = new Map();
    let timerId = 0;
    const control = key => ({
        type: 'checkbox', dataset: { playlistOption: key },
        addEventListener(type, fn) { this[type] = fn; }
    });
    const controls = [
        control('markedOnly'), control('markedOnly'),
        control('markAllWatchedOnEnd'), control('markAllWatchedOnEnd')
    ];
    const node = () => ({
        style: {}, querySelectorAll: () => [], classList: { contains: () => true, remove() {} }
    });
    const ids = {
        eventsPlaylistSettings: parking ? null : { cloneNode: () => ({}) },
        videoShortcuts: { parentNode: { insertBefore() {} } },
        eventsPlaylistResume: { addEventListener() {} },
        videoModal: node(), timelineTrack: node(), timelineScrubber: node(), timelinePlayhead: node()
    };
    const handlers = new Map();
    const player = ids.videoPlayer = {
        duration: 40, currentTime: 0, paused: true, seeking: false, ended: false, readyState: 0,
        addEventListener(type, fn) {
            if (!handlers.has(type)) handlers.set(type, []);
            handlers.get(type).push(fn);
        },
        pause() { this.paused = true; },
        emit(type) { for (const fn of handlers.get(type) || []) fn(); }
    };
    const document = {
        hidden: false, getElementById: id => ids[id] || null,
        querySelectorAll: () => controls
    };
    let stored = saved;
    const sandbox = {
        BYD: { core: { toast() {} }, i18n: { t: key => key } },
        document, console,
        localStorage: { getItem: () => stored, setItem: (key, value) => { stored = value; } },
        fetch(url) { return new Promise((resolve, reject) => requests.push({ url, resolve, reject })); },
        setTimeout(fn) { const id = ++timerId; timers.set(id, fn); return id; },
        clearTimeout(id) { timers.delete(id); }
    };
    sandbox.window = sandbox;
    vm.runInNewContext(source, sandbox);
    const events = sandbox.BYD.events;
    events._refreshRecordingNav = () => {};
    events._listHidden = () => false;
    events._canSeekRecording = () => true;
    events._recordingFilterParams = () => [];
    events._activeRecording = { id: 'clip' };
    events._openAdjacentRecording = (key, rec) => { events.opened = rec; };
    events._activeRecordingIndex = () => 0;
    events.currentPage = 1;
    events.initPlaylist(player);
    const load = type => events.loadTimeline({ type, filename: type + '.mp4' }, player);
    const reply = (request, data, ok = true) => request.resolve({ ok, json: async () => data });
    return { events, player, controls, ids, stored: () => JSON.parse(stored), requests, timers, load, reply };
}

const data = {
    durationMs: 20000,
    events: [
        { type: 'animal', start: 15000, end: 17000 },
        { type: 'motion', start: 3000, end: 5000 },
        { type: 'person', start: 4000, end: 6000 },
        { type: 'car', start: 6000, end: 7000 },
        { type: 'bike', start: 15000, end: 16000 },
        { type: 'unknown', start: 0, end: 20000 },
        { type: 'person', start: null, end: 1000 },
        { type: 'motion', start: 19000, end: 18000 }
    ],
    preRecordMs: 1000, requestedPreRecordMs: 2000,
    deterrents: [{ type: 'cloud', tMs: 10000 }]
};

async function run() {
    const f = setup(null);
    const { events, player, controls, requests, load, reply } = f;
    assert.strictEqual(events._playlist.markedOnly, false);
    assert.strictEqual(events._playlist.markAllWatchedOnEnd, false);
    controls[2].checked = true;
    controls[2].change();
    assert.strictEqual(controls[3].checked, true);
    assert.strictEqual(f.stored().markAllWatchedOnEnd, true);
    assert.strictEqual(setup(JSON.stringify(f.stored())).controls[2].checked, true);
    assert.strictEqual(setup('{"markAllWatchedOnEnd":"true"}').controls[2].checked, false);
    controls[0].checked = true;
    controls[0].change();
    assert.strictEqual(controls[1].checked, true);
    assert.strictEqual(f.stored().markedOnly, true);
    assert.strictEqual(setup(JSON.stringify(f.stored())).controls[0].checked, true);
    assert.strictEqual(setup('{"markedOnly":"true"}').controls[0].checked, false);

    // At the end of a playlist the skipped kinds are marked too, but only when nothing else is left unwatched.
    for (const [saved, left, marks, asked] of [
        ['{"markAllWatchedOnEnd":true,"skipCam":true}', 'end', true, 2],
        ['{"markAllWatchedOnEnd":true,"skipCam":true}', 'found', false, 2],
        ['{"markAllWatchedOnEnd":true}', 'end', false, 1],
        ['{"skipCam":true}', 'end', false, 1]
    ]) {
        const end = setup(saved);
        end.events._playlist.direction = 1;
        end.player.ended = true;
        let marked = false;
        end.events.markAllWatched = async skip => { marked = skip; };
        const pending = end.events.seekPlaylist(false);
        end.reply(end.requests[0], { success: true, status: 'end' });
        for (let i = 0; i < 5; i++) await flush();
        assert.strictEqual(end.requests.length, asked);
        if (asked === 2) {
            assert.strictEqual(end.requests[1].url, '/api/recordings/adjacent?resume=1&step=-1&skip_cam_=1');
            end.reply(end.requests[1], { success: true, status: left });
        }
        await pending;
        assert.strictEqual(marked, marks);
    }

    assert.deepStrictEqual(JSON.parse(JSON.stringify(events._markedRanges(data, 40))),
        [[1, 3], [6, 14], [19, 21], [30, 34]]);
    assert.deepStrictEqual(JSON.parse(JSON.stringify(events._markedRanges({
        events: [{ type: 'motion', start: 0, end: 0 }, { type: 'bike', start: 39000, end: 50000 }]
    }, 40))), [[0, 1], [39, 40]]);

    const pending = load('sentry');
    let starts = 0;
    events._startAfterTimeline(player, pending, () => { starts++; player.paused = false; });
    assert.strictEqual(starts, 0);
    reply(requests.shift(), data);
    await pending;
    await flush();
    assert.strictEqual(starts, 1);
    assert.strictEqual(player.currentTime, 1, 'skip intro before autoplay');
    player.currentTime = 2;
    player.emit('timeupdate');
    assert.strictEqual(player.currentTime, 2);
    player.currentTime = 3;
    player.emit('timeupdate');
    assert.strictEqual(player.currentTime, 6);
    player.currentTime = 14;
    player.emit('timeupdate');
    assert.strictEqual(player.currentTime, 19);
    player.currentTime = 21;
    player.emit('timeupdate');
    assert.strictEqual(player.currentTime, 30);

    // Paused scrubbing is unrestricted; resuming in a gap jumps forward.
    player.paused = true;
    player.currentTime = 15;
    player.emit('seeked');
    assert.strictEqual(player.currentTime, 15);
    player.paused = false;
    player.emit('play');
    assert.strictEqual(player.currentTime, 19);
    events._scrubbing = true;
    player.currentTime = 22;
    player.emit('timeupdate');
    assert.strictEqual(player.currentTime, 22);
    events._scrubbing = false;

    // Stop at the last marked range, not at the unmarked end of the file.
    player.currentTime = 34;
    player.emit('timeupdate');
    assert.strictEqual(player.paused, true);
    assert.strictEqual(events._playlistClipEnded(player), true);
    assert.strictEqual(requests.length, 0, 'Stop is still the default');
    player.paused = false;
    player.emit('play');
    assert.strictEqual(player.currentTime, 1);
    assert.strictEqual(events._playlistClipEnded(player), false);

    // Both directions follow the existing adjacent-recording request and filters.
    for (const direction of [-1, 1]) {
        events._playlist.direction = direction;
        events._playlist.skipDvrOn = true;
        player.currentTime = 34;
        player.emit('timeupdate');
        const request = requests.shift();
        assert.ok(request.url.includes('step=' + direction));
        assert.ok(request.url.includes('fromId=clip'));
        assert.ok(request.url.includes('skip_dvr_=1'));
        reply(request, { success: true, status: 'found', recording: { id: 'next' }, page: 1 });
        await flush();
        assert.strictEqual(events.opened.id, 'next');
        player.paused = false;
        player.emit('play');
    }

    // No detections, invalid detections, missing sidecar, non-Sentry: full clip.
    for (const [type, sidecar, ok] of [
        ['sentry', { events: [], preRecordMs: 1000, requestedPreRecordMs: 2000 }, true],
        ['sentry', { events: [{ type: 'motion', start: 40000, end: 50000 }] }, true],
        ['sentry', data, false], ['normal', data, true], ['oemDashcam', data, true],
        ['proximity', data, true], ['replay', data, true]
    ]) {
        const loading = load(type);
        reply(requests.shift(), sidecar, ok);
        await loading;
        player.currentTime = 0;
        player.emit('timeupdate');
        assert.strictEqual(player.currentTime, 0);
        player.currentTime = 39;
        player.emit('timeupdate');
        assert.strictEqual(player.paused, false);
        assert.strictEqual(events._playlistClipEnded(player), false);
    }

    // An earlier clip's late sidecar cannot control the next one.
    const stale = load('sentry');
    const old = requests.shift();
    const current = load('normal');
    reply(requests.shift(), data);
    await current;
    reply(old, data);
    await stale;
    assert.strictEqual(events._markedPlayback, null);

    // Timeout falls back to full playback, and late data must not start skipping.
    player.paused = true;
    player.currentTime = 0;
    const slow = load('sentry');
    const slowRequest = requests.shift();
    events._startAfterTimeline(player, slow, () => { starts++; player.paused = false; });
    Array.from(f.timers.values())[0]();
    await flush();
    assert.strictEqual(starts, 2);
    reply(slowRequest, data);
    await slow;
    player.emit('timeupdate');
    assert.strictEqual(player.currentTime, 0);

    // Opting out immediately restores normal playback.
    controls[0].checked = false;
    controls[0].change();
    player.currentTime = 14;
    player.emit('timeupdate');
    assert.strictEqual(player.currentTime, 14);

    const parking = setup('{"markedOnly":true}', true);
    const parkingLoad = parking.load('sentry');
    parking.reply(parking.requests.shift(), data);
    await parkingLoad;
    assert.strictEqual(parking.events._markedPlayback, null);
    console.log('events_marked_playback_harness: passed');
}

run().catch(error => { console.error(error); process.exitCode = 1; });
