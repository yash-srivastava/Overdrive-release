'use strict';

// Run with: node app/src/test/js/map_touch_scroll_harness.js
// Phone browsers: one finger scrolls the page, two fingers move the map, with a hint.
// The car app and mouse devices keep one-finger drag.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const source = fs.readFileSync(path.join(__dirname, '../../main/assets/web/shared/theme.js'), 'utf8');

function setup({ coarse = true, hoverNone = true, touchPoints = 5, embed = false, bridge = false, touchZoom = true } = {}) {
    const attrs = embed ? { 'data-android-embed': '1' } : {};
    const timers = [];
    const context = {
        console, navigator: { language: 'en', maxTouchPoints: touchPoints },
        localStorage: { getItem: () => null, setItem() {} },
        document: {
            readyState: 'complete', body: null,
            documentElement: {
                setAttribute: (k, v) => { attrs[k] = v; },
                getAttribute: k => attrs[k],
                style: { setProperty() {} }
            },
            addEventListener() {},
            querySelector: () => null,
            querySelectorAll: () => [],
            createElement: () => ({ style: {}, setAttribute() {} })
        },
        addEventListener() {},
        matchMedia: q => ({ matches: q === '(pointer: coarse)' ? coarse : q === '(hover: none)' ? hoverNone : false, addEventListener() {} }),
        MutationObserver: class { observe() {} disconnect() {} },
        fetch: () => new Promise(() => {}),
        setTimeout: fn => { timers.push(fn); return timers.length; },
        clearTimeout() {},
        L: {
            control: { attribution: () => ({ addTo() { return this; } }) },
            tileLayer: () => ({ addTo() { return this; }, on() {}, getContainer: () => null })
        }
    };
    if (bridge) context.AndroidBridge = {};
    context.window = context;
    vm.runInNewContext(source, context);

    const listeners = {};
    const children = [];
    const box = {
        addEventListener: (type, fn, opts) => {
            assert.ok(opts && opts.passive, type + ' listener must stay passive so the page can scroll');
            listeners[type] = fn;
        },
        removeEventListener: (type, fn) => { if (listeners[type] === fn) delete listeners[type]; },
        appendChild: el => { el.parentNode = box; children.push(el); },
        removeChild: el => { children.splice(children.indexOf(el), 1); el.parentNode = null; }
    };
    let dragging = true;
    const removers = [];
    const map = {
        attributionControl: {},
        dragging: { enabled: () => dragging, disable: () => { dragging = false; }, enable: () => { dragging = true; } },
        touchZoom: { enabled: () => touchZoom },
        getContainer: () => box,
        on: (type, fn) => { if (type === 'remove') removers.push(fn); }
    };
    context.BYD.i18n = { t: k => k === 'map.two_finger_hint' ? 'Deux doigts' : k };
    context.BYD.theme.attachMapTiles(map);
    const touch = (type, n) => listeners[type] && listeners[type]({ touches: new Array(n).fill({}) });
    return { theme: context.BYD.theme, map, dragging: () => dragging, listeners, children, touch, timers,
        remove: () => removers.forEach(fn => fn()) };
}

// Phone browser: drag off, hint on a one-finger move, hidden by two fingers.
let s = setup();
assert.strictEqual(s.dragging(), false);
s.touch('touchmove', 1);
const hints = s.children.filter(el => el.className === 'map-touch-hint');
assert.strictEqual(hints.length, 1);
assert.strictEqual(hints[0].textContent, 'Deux doigts');
assert.strictEqual(hints[0].style.display, '');
assert.match(hints[0].style.cssText, /pointer-events:none/);
s.touch('touchstart', 2);
assert.strictEqual(hints[0].style.display, 'none');
s.touch('touchmove', 1);
assert.strictEqual(s.children.length, 1, 'the hint is reused, not stacked');
s.timers[s.timers.length - 1]();
assert.strictEqual(hints[0].style.display, 'none', 'the hint fades out on its own');
s.touch('touchmove', 2);
assert.strictEqual(hints[0].style.display, 'none', 'no hint while two fingers move the map');

assert.strictEqual(s.theme.isPhoneTouch(), true);

// A full-screen map that turns one-finger drag back on shows no hint.
s.map.dragging.enable();
s.touch('touchmove', 1);
assert.strictEqual(hints[0].style.display, 'none');

// Removing the map (Trips re-creates maps in the same div) leaves no listener or hint behind.
s.remove();
assert.deepStrictEqual(Object.keys(s.listeners), []);
assert.strictEqual(s.children.length, 0);

// A stylus touchscreen reports pointer: fine but cannot hover: still a phone.
assert.strictEqual(setup({ coarse: false }).dragging(), false);

// Car app (stamped or bridged), mouse devices (touch laptops included) and maps without pinch keep one-finger drag.
for (const opts of [{ embed: true }, { bridge: true }, { coarse: false, hoverNone: false }, { touchPoints: 0 }, { touchZoom: false }]) {
    s = setup(opts);
    assert.strictEqual(s.dragging(), true, JSON.stringify(opts));
    assert.deepStrictEqual(Object.keys(s.listeners), [], JSON.stringify(opts));
    if (opts.touchZoom !== false) assert.strictEqual(s.theme.isPhoneTouch(), false, JSON.stringify(opts));
}

console.log('map touch scroll harness: ok');
