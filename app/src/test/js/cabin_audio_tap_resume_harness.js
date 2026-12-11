// Run: node app/src/test/js/cabin_audio_tap_resume_harness.js
//
// Listening asks for Face ID / fingerprint before the socket opens. iOS may leave Web Audio
// suspended after that sheet and only lets a tap resume it, so when the context isn't running
// once the socket opens, the next tap anywhere resumes it. A running context adds no listener.
// For touch, only touchend / pointerup / click carry the user gesture that may resume audio;
// pointerdown does not, so it must neither resume nor use up the listener.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const source = fs.readFileSync(path.join(__dirname,
    '../../main/assets/web/shared/cabin-audio.js'), 'utf8');

function load({ suspendAfterTicket }) {
    let inGesture = false;
    let context = null;
    const docListeners = {};
    class FakeAudioContext {
        constructor() { this.state = 'suspended'; this.sampleRate = 48000; context = this; }
        resume() { if (inGesture) this.state = 'running'; return Promise.resolve(); }
        createGain() { return { gain: {}, connect() {}, disconnect() {} }; }
        close() { this.state = 'closed'; return Promise.resolve(); }
        get destination() { return {}; }
    }
    const sockets = [];
    class FakeWebSocket { constructor(url) { this.url = url; sockets.push(this); } close() {} }
    const sandbox = {
        window: {},
        document: {
            addEventListener(type, fn) { (docListeners[type] = docListeners[type] || []).push(fn); },
            removeEventListener(type, fn) {
                docListeners[type] = (docListeners[type] || []).filter(f => f !== fn);
            }
        },
        location: { protocol: 'https:', host: 'car.example' },
        WebSocket: FakeWebSocket,
        setTimeout, clearTimeout, Promise, JSON, Date, Math, Int16Array, Float32Array, ArrayBuffer,
        fetch(url) {
            if (url.indexOf('/api/communicate/status') === 0) {
                return Promise.resolve({ ok: true, json: () => Promise.resolve({ carState: 'on' }) });
            }
            if (url === '/api/communicate/listen-ticket') {
                // The Face ID sheet was up while this request ran.
                if (suspendAfterTicket) context.state = 'suspended';
                return Promise.resolve({ ok: true, json: () => Promise.resolve({ ticket: 't1' }) });
            }
            return Promise.reject(new Error('unexpected ' + url));
        }
    };
    sandbox.window = sandbox;
    sandbox.window.AudioContext = FakeAudioContext;
    vm.runInNewContext(source, sandbox);
    return {
        api: sandbox.CabinAudio,
        sockets,
        docListeners,
        context: () => context,
        // A finger tap: pointerdown (no gesture yet), then touchend and pointerup (gesture), then click.
        tap() {
            const fire = (type, gesture) => {
                inGesture = gesture;
                for (const fn of (docListeners[type] || []).slice()) fn({ type });
                inGesture = false;
            };
            fire('pointerdown', false);
            fire('touchend', true);
            fire('pointerup', true);
            fire('click', true);
        },
        pressOnly() {
            for (const fn of (docListeners.pointerdown || []).slice()) fn({ type: 'pointerdown' });
        },
        startInGesture() {
            inGesture = true;
            const started = sandbox.CabinAudio.start();
            inGesture = false;
            return started;
        }
    };
}

function listenerCount(docListeners) {
    return ['pointerdown', 'touchend', 'pointerup', 'click']
        .reduce((n, type) => n + (docListeners[type] || []).length, 0);
}

async function settle() {
    for (let i = 0; i < 20; i++) await new Promise(r => setImmediate(r));
}

(async () => {
    // Suspended after the sheet: the next tap resumes audio, and the listener goes away.
    const ios = load({ suspendAfterTicket: true });
    await ios.startInGesture();
    await settle();
    assert.strictEqual(ios.sockets.length, 1, 'socket opened with the ticket');
    assert.ok(ios.sockets[0].url.indexOf('t1') >= 0, 'ticket on the socket URL');
    assert.strictEqual(ios.context().state, 'suspended', 'no tap yet');
    assert.ok(listenerCount(ios.docListeners) > 0, 'waits for a tap');
    ios.pressOnly();
    await settle();
    assert.strictEqual(ios.context().state, 'suspended', 'a press alone is no gesture');
    assert.ok(listenerCount(ios.docListeners) > 0, 'a press alone does not use up the listener');
    ios.tap();
    await settle();
    assert.strictEqual(ios.context().state, 'running', 'tap resumed audio');
    assert.strictEqual(listenerCount(ios.docListeners), 0, 'listener removed after the tap');

    // Running all along (lock off, or a browser that kept audio): nothing is added.
    const plain = load({ suspendAfterTicket: false });
    await plain.startInGesture();
    await settle();
    assert.strictEqual(plain.sockets.length, 1);
    assert.strictEqual(plain.context().state, 'running');
    assert.strictEqual(listenerCount(plain.docListeners), 0, 'no tap listener when audio runs');

    // Stopping before the tap removes the listener too.
    const stopped = load({ suspendAfterTicket: true });
    await stopped.startInGesture();
    await settle();
    assert.ok(listenerCount(stopped.docListeners) > 0);
    stopped.api.stop();
    assert.strictEqual(listenerCount(stopped.docListeners), 0, 'stop removes the tap listener');

    console.log('cabin audio tap-resume harness: ok');
})().catch(error => { console.error(error); process.exit(1); });
