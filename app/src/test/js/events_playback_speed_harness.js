'use strict';

// Exercise the real shared clip transport with a minimal DOM and media element.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const web = path.resolve(__dirname, '../../main/assets/web');
const source = fs.readFileSync(path.join(web, 'shared/events.js'), 'utf8');
const markup = fs.readFileSync(path.join(web, 'shared/video-player.js'), 'utf8');

function element(attrs = {}) {
    const listeners = new Map();
    const classes = new Set();
    return {
        style: {}, textContent: '', hidden: false,
        classList: {
            toggle(name, on) { if (on) classes.add(name); else classes.delete(name); },
            contains: name => classes.has(name),
            remove: name => classes.delete(name)
        },
        addEventListener(name, fn) { listeners.set(name, fn); },
        removeEventListener(name) { listeners.delete(name); },
        emit(name, target = this) { if (listeners.has(name)) listeners.get(name)({ target, stopPropagation() {} }); },
        getAttribute: name => attrs[name],
        hasAttribute: name => Object.prototype.hasOwnProperty.call(attrs, name),
        setAttribute(name, value) { attrs[name] = value; },
        closest() { return this; }
    };
}

const slider = markup.match(/<input[^>]*id="videoSpeedSlider"[^>]*>/)[0];
for (const attr of ['min="0.1"', 'max="10"', 'step="0.1"']) assert.ok(slider.includes(attr));
const presets = Array.from(markup.matchAll(/data-speed="([\d.]+)"/g), m => element({ 'data-speed': m[1] }));
const steps = Array.from(markup.matchAll(/data-speed-step="(-?1)"/g), m => element({ 'data-speed-step': m[1] }));
assert.deepStrictEqual(steps.map(b => b.getAttribute('data-speed-step')), ['-1', '1']);
const preset = rate => presets.find(b => Number(b.getAttribute('data-speed')) === rate);
for (const rate of [0.1, 1, 4, 4.5, 5, 10]) assert.ok(preset(rate));
const ids = {};
for (const id of ['timelineScrubber', 'timelinePlayhead', 'videoPlayPauseBtn', 'videoMuteBtn',
    'videoSpeedBtn', 'videoSpeedLabel', 'videoSpeedPanel', 'videoSpeedSlider', 'videoPlayer']) ids[id] = element();
const panel = ids.videoSpeedPanel;
panel.querySelectorAll = () => presets;
const video = ids.videoPlayer;
let actualRate = 1;
let refused = null;
Object.defineProperty(video, 'playbackRate', {
    get: () => actualRate,
    set(rate) { if (rate === refused) throw new Error('Unsupported rate'); actualRate = rate; }
});
const document = Object.assign(element(), {
    documentElement: { lang: 'en' },
    getElementById: id => ids[id] || null,
    querySelector: () => null
});
const sandbox = { document, console, PointerEvent: function () {} };
sandbox.window = sandbox;
vm.runInNewContext(source, sandbox);
const events = sandbox.BYD.events;
events.bindTransport(video);

function expect(rate) {
    assert.strictEqual(video.playbackRate, rate);
    assert.strictEqual(Number(ids.videoSpeedSlider.value), rate);
    assert.strictEqual(ids.videoSpeedLabel.textContent, rate.toFixed(1) + '×');
    for (const button of presets) {
        const active = Number(button.getAttribute('data-speed')) === rate;
        assert.strictEqual(button.classList.contains('active'), active);
        assert.strictEqual(button.getAttribute('aria-pressed'), String(active));
    }
}
function key(k) { assert.strictEqual(events.handlePlayerKey({ key: k }), true); }
function slide(rate) { ids.videoSpeedSlider.value = String(rate); ids.videoSpeedSlider.emit('input'); }
function click(button) { panel.emit('click', button); }

expect(1);
key(']'); expect(1.1);
click(steps[0]); expect(1);
click(preset(4.5)); expect(4.5);
key('>'); expect(4.6);
slide(9.9); expect(9.9);
click(steps[1]); expect(10);
key(']'); expect(10);
slide(0.1); expect(0.1);
click(steps[0]); expect(0.1);
key('['); expect(0.1);
// Every tenth is reachable in both directions without accumulated drift.
for (let i = 2; i <= 100; i++) { key(']'); expect(i / 10); }
for (let i = 99; i >= 1; i--) { click(steps[0]); expect(i / 10); }
click(preset(5)); expect(5);
video.playbackRate = 3.7; video.emit('ratechange'); expect(3.7);
refused = 10;
click(preset(10)); expect(3.7);
refused = null;
events.unbindTransport();
click(steps[1]); expect(3.7);
events.bindTransport(video); expect(1);
console.log('events_playback_speed_harness: passed');
