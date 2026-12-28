'use strict';

// Run with: node app/src/test/js/slider_scroll_guard_harness.js
// Scrolling the page from a slider must not change it; a sideways slide or a tap still does.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const web = path.join(__dirname, '../../main/assets/web');
const core = fs.readFileSync(path.join(web, 'shared/core.js'), 'utf8');
const from = core.indexOf('// Sliders: the browser moves the thumb');
assert.ok(from > 0, 'slider guard not found at the end of core.js');
const guard = core.slice(from);

function page(touchAction) {
    const listeners = {};
    const timers = [];
    const heard = [];
    let now = 1000;
    const window = {
        addEventListener: (type, fn, opts) => {
            const capture = opts === true || (opts && opts.capture);
            assert.ok(capture, type + ' must be heard before the page handlers');
            if (/^touch|scroll/.test(type)) assert.ok(opts.passive, type + ' must not delay scrolling');
            (listeners[type] = listeners[type] || []).push(fn);
        }
    };
    class Event { constructor(type) { this.type = type; } }
    const fire = (el, e) => {
        let stopped = false;
        e.target = el;
        e.stopImmediatePropagation = () => { stopped = true; };
        for (const fn of listeners[e.type] || []) { fn(e); if (stopped) return; }
        if (e.type === 'input' || e.type === 'change') heard.push(e.type + ':' + el.value);
    };
    vm.runInNewContext(guard, {
        window, Event, Date: { now: () => now }, setTimeout: fn => timers.push(fn),
        getComputedStyle: el => ({ touchAction: el.touchAction || 'auto' })
    });
    const slider = { tagName: 'INPUT', type: 'range', value: '40', disabled: false, touchAction, dispatchEvent: e => fire(slider, e) };
    // What the browser does by itself: the thumb follows the finger, then the event fires.
    const native = v => { if (slider.value !== v) { slider.value = v; fire(slider, { type: 'input' }); } };
    // elsewhere: fingers on the screen but not on this element.
    const touch = (type, x, y, fingers = 1, el = slider, elsewhere = 0) => {
        const at = n => Array.from({ length: n }, () => ({ clientX: x, clientY: y }));
        fire(el, { type, targetTouches: at(fingers), touches: at(fingers + elsewhere) });
    };
    return {
        slider, heard, native, touch, fire,
        flush: () => { while (timers.length) timers.shift()(); },
        lift: () => { touch('touchend', 0, 0, 0); fire(slider, { type: 'change' }); while (timers.length) timers.shift()(); },
        scrolled: () => fire({}, { type: 'scroll' }),
        wait: ms => { now += ms; }
    };
}

// Scroll that starts on the track: nothing reaches the page and the value is back at once.
let p = page();
p.touch('touchstart', 100, 300);
p.native('15');
assert.strictEqual(p.slider.value, '40', 'the thumb must not jump on touch');
p.touch('touchmove', 103, 280);
p.touch('touchmove', 180, 200);
p.native('70');
p.lift();
assert.strictEqual(p.slider.value, '40');
assert.deepStrictEqual(p.heard, []);

// The guard is over once the finger is up: keyboard, mouse and screen readers are untouched.
p.native('41');
p.fire(p.slider, { type: 'change' });
assert.deepStrictEqual(p.heard, ['input:41', 'change:41']);

// The browser takes the gesture over for scrolling (touchcancel).
p = page();
p.touch('touchstart', 100, 300);
p.native('15');
p.touch('touchcancel', 0, 0, 0);
p.flush();
assert.strictEqual(p.slider.value, '40');
assert.deepStrictEqual(p.heard, []);

// Sideways slide: the slider follows the finger, also when it drifts up or down later.
p = page();
p.touch('touchstart', 100, 300);
p.native('42');
p.touch('touchmove', 112, 303);
p.native('45');
p.touch('touchmove', 130, 360);
p.native('50');
p.lift();
assert.deepStrictEqual(p.heard, ['input:45', 'input:50', 'change:50']);

// Tap on the track: same result as before.
p = page();
p.touch('touchstart', 200, 300);
p.native('80');
p.touch('touchmove', 202, 301);
p.lift();
assert.strictEqual(p.slider.value, '80');
assert.deepStrictEqual(p.heard, ['input:80', 'change:80']);

// A touch that stops a moving page is not a tap, but a slide from there still works.
p = page();
p.scrolled();
p.wait(50);
p.touch('touchstart', 100, 300);
p.native('15');
p.lift();
assert.strictEqual(p.slider.value, '40');
assert.deepStrictEqual(p.heard, []);
p.scrolled();
p.wait(50);
p.touch('touchstart', 100, 300);
p.touch('touchmove', 120, 300);
p.native('20');
p.lift();
assert.deepStrictEqual(p.heard, ['input:20', 'change:20']);
p.scrolled();
p.wait(500);
p.touch('touchstart', 100, 300);
p.native('60');
p.lift();
assert.strictEqual(p.slider.value, '60', 'a page at rest takes taps again');

// Two fingers on the slider: no value change.
p = page();
p.touch('touchstart', 100, 300);
p.native('15');
p.touch('touchstart', 200, 300, 2);
p.lift();
assert.strictEqual(p.slider.value, '40');
assert.deepStrictEqual(p.heard, []);

// A second finger landing on it during a slide doesn't lose the final change.
p = page();
p.touch('touchstart', 100, 300);
p.touch('touchmove', 120, 300);
p.native('50');
p.touch('touchstart', 120, 300, 2);
p.lift();
assert.deepStrictEqual(p.heard, ['input:50', 'change:50']);

// A thumb already resting on the page: a scroll from the slider is still a scroll, a tap still a tap.
p = page();
p.touch('touchstart', 100, 300, 1, p.slider, 1);
p.native('15');
p.touch('touchmove', 101, 240, 1, p.slider, 1);
p.native('16');
p.touch('touchend', 0, 0, 0, p.slider, 1);
p.fire(p.slider, { type: 'change' });
p.flush();
assert.strictEqual(p.slider.value, '40');
assert.deepStrictEqual(p.heard, []);
p.touch('touchstart', 200, 300, 1, p.slider, 1);
p.native('80');
p.touch('touchend', 0, 0, 0, p.slider, 1);
assert.deepStrictEqual(p.heard, ['input:80']);

// The page can't scroll from a touch-action: none slider (video player): the browser keeps it all.
p = page('none');
p.touch('touchstart', 100, 300);
p.native('15');
assert.deepStrictEqual(p.heard, ['input:15']);

// Other fields are left alone.
p = page();
const text = { tagName: 'INPUT', type: 'text', value: 'a' };
p.touch('touchstart', 100, 300, 1, text);
p.fire(text, { type: 'input' });
assert.deepStrictEqual(p.heard, ['input:a']);

// The trip timeline slider must let the page scroll vertically.
const trips = fs.readFileSync(path.join(web, 'local/trips.html'), 'utf8');
assert.match(trips, /#timelineSlider \{\s*touch-action: pan-y;/);

console.log('slider scroll guard harness: ok');
