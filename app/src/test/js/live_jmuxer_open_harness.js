'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = fs.readFileSync(path.resolve(__dirname, '../../main/assets/web/shared/stream.js'), 'utf8');

function fixture() {
    const sockets = [], packets = [], revoked = [], stages = [], timers = new Map();
    let next = 0, plays = 0;
    const video = {
        style: { removeProperty() {} }, classList: { add() {}, remove() {} },
        play() { plays++; return Promise.resolve(); }
    };
    class Socket {
        constructor(url) {
            this.url = url;
            this.readyState = Socket.CONNECTING;
            sockets.push(this);
        }
        close() { this.readyState = 3; }
    }
    Socket.OPEN = 1;
    Socket.CONNECTING = 0;
    class Mux {
        constructor(options) {
            this.ready = options.onReady;
            this.url = 'blob:local';
        }
        feed({ video }) { packets.push([...video]); }
        destroy() { this.destroyed = true; }
    }
    const env = {
        navigator: { userAgent: 'Android' }, location: { protocol: 'https:', host: 'local.invalid' },
        document: { getElementById: name => name === 'hw_player' ? video : null },
        console: { log() {}, warn() {}, error() {} },
        URL: { revokeObjectURL: url => revoked.push(url) },
        MediaSource: class {}, JMuxer: Mux, WebSocket: Socket,
        setInterval: () => 1, clearInterval() {},
        setTimeout(fn, ms) { timers.set(next, { fn, ms }); return next++; },
        clearTimeout(id) { timers.delete(id); }
    };
    env.window = env;
    vm.runInNewContext(source, env);
    env.BYD.i18n = { t: key => key };
    const stream = env.BYD.stream;
    stream.setStagePhase = (...args) => stages.push(args);
    function start() {
        stream.streamStarted = true;
        stream.currentViewMode = 0;
        assert.equal(stream.initJMuxer(), true);
        return stream.jmuxer;
    }
    function timer(ms) {
        assert.equal(timers.size, 1);
        const item = [...timers.values()][0];
        assert.equal(item.ms, ms);
        return item.fn;
    }
    return { stream, start, timer, env, timers, packets, sockets, revoked, stages, plays: () => plays };
}

async function run() {
    for (const readyFirst of [true, false]) {
        const { stream, start, timer, sockets, timers, packets, plays } = fixture();
        const mux = start();
        if (readyFirst) mux.ready();
        stream.connectWebSocket();
        stream.connectWebSocket();
        if (!readyFirst) {
            assert.equal(sockets.length, 0);
            assert.equal(stream._frameStatusLive, false);
            const lateTimeout = timer(10000);
            mux.ready();
            lateTimeout();
        }
        mux.ready();
        stream.connectWebSocket();
        assert.equal(sockets.length, 1);
        assert.equal(timers.size, 0);
        assert.equal(plays(), 1);
        const socket = stream.ws;
        socket.readyState = 1;
        socket.onopen();
        assert.equal(stream._frameStatusLive, false);
        for (const nal of [7, 5, 1]) socket.onmessage({ data: Uint8Array.of(nal).buffer });
        assert.deepEqual(packets, [[7], [5], [1]]);
        assert.equal(stream._frameStatusLive, true);
        socket.onclose({ code: 1006 });
        timer(2000)();
        assert.equal(sockets.length, 2);
        stream.stopStream();
        assert.equal(sockets[1].onmessage, null);
    }

    {
        const { stream, start, sockets, plays, revoked } = fixture();
        const first = start();
        stream.connectWebSocket();
        first.ready(false);
        first.ready(false);
        first.ready(true);
        assert.equal(plays(), 2);
        assert.equal(sockets.length, 1);
        first.url = 'blob:reset';
        first.mseReady = false;
        stream.stopStream();
        assert.deepEqual(revoked, ['blob:reset']);
        const second = start();
        stream.connectWebSocket();
        first.ready(true);
        assert.equal(plays(), 2);
        assert.equal(sockets.length, 1);
        second.ready(false);
        assert.equal(plays(), 3);
        assert.equal(sockets.length, 2);
    }

    for (const action of ['stop', 'background', 'timeout']) {
        const { stream, start, timer, sockets, timers, revoked, stages, plays } = fixture();
        const first = start();
        stream.connectWebSocket();
        const expire = timer(10000);
        if (action === 'background') stream.pauseForBackground();
        else if (action === 'timeout') expire();
        else stream.stopStream();
        assert.equal(first.destroyed, true);
        assert.equal(stream.streamStarted, false);
        assert.equal(timers.size, 0);
        assert.deepEqual(revoked, ['blob:local']);
        assert.deepEqual(stages, action === 'timeout' ? [['error', 'stream.decoder_failed']] : []);
        assert.equal(stream._backgroundResumeMode, action === 'background' ? 0 : null);
        const second = start();
        stream.connectWebSocket();
        first.ready();
        expire();
        assert.equal(plays(), 0);
        assert.equal(sockets.length, 0);
        second.ready();
        assert.equal(plays(), 1);
        assert.equal(sockets.length, 1);
    }

    for (const mode of ['iOS', 'forced', 'missing', 'throws']) {
        const { stream, env, timers, sockets } = fixture();
        if (mode === 'iOS') stream.isIOS = true;
        if (mode === 'forced') stream.forceBroadway = true;
        if (mode === 'missing') delete env.JMuxer;
        if (mode === 'throws') env.JMuxer = class { constructor() { throw Error('unsupported'); } };
        stream.initBroadway = async () => { stream.decoderMode = 'broadway'; return true; };
        assert.equal(await stream.initDecoder(), true);
        stream.connectWebSocket();
        assert.equal(sockets[0].url, 'wss://local.invalid/ws?decoder=broadway');
        assert.equal(timers.size, 0);
        assert.equal(stream._muxSession, null);
    }

    {
        const { stream, timers, sockets } = fixture();
        stream.streamStarted = true;
        stream.decoderMode = 'webcodecs';
        stream.sotaPlayer = { stop() {} };
        const fallback = stream.fallbackFromWebCodecs();
        stream.stopStream();
        await fallback;
        assert.equal(sockets.length, 0);
        assert.equal(timers.size, 0);
    }

    const { stream, sockets } = fixture();
    let starts = 0;
    stream.decoderMode = 'webcodecs';
    stream.sotaPlayer = { start() { starts++; }, stop() {} };
    stream.connectWebSocket();
    assert.equal(starts, 1);
    await stream.fallbackFromWebCodecs();
    assert.equal(sockets.length, 0);
    stream.jmuxer.ready();
    assert.equal(sockets.length, 1);
    console.log('JMuxer sourceopen, cancellation, retry and decoder selection passed');
}

run().catch(error => { console.error(error); process.exitCode = 1; });
