// Run with: node app/src/test/js/app_tabs_flat_simple_harness.js
// Surveillance opts in to a flat layout in Simple mode: app-tabs.js shows every panel and the page hides the
// tab strip, while surveillance.js enables Apply for, and saves, every dirty tab. Other pages keep their tabs.
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const web = path.join(__dirname, '../../main/assets/web');
const read = (file) => fs.readFileSync(path.join(web, file), 'utf8');
// Objects made inside the vm realm compare by value after a JSON round trip.
const plain = (v) => JSON.parse(JSON.stringify(v));

function element(attrs) {
    const a = Object.assign({}, attrs);
    const classes = new Set();
    const handlers = {};
    return {
        style: {}, tabIndex: 0, scrollWidth: 0, clientWidth: 0,
        setAttribute(k, v) { a[k] = String(v); if (k === 'tabindex') this.tabIndex = Number(v); },
        getAttribute(k) { return k in a ? a[k] : null; },
        hasAttribute(k) { return k in a; },
        removeAttribute(k) { delete a[k]; },
        classList: { add(c) { classes.add(c); }, remove(c) { classes.delete(c); }, contains(c) { return classes.has(c); } },
        addEventListener(k, fn) { handlers[k] = fn; },
        click() { if (handlers.click) handlers.click({ currentTarget: this }); },
        getClientRects() { return [1]; },
        scrollIntoView() { this.scrolled = (this.scrolled || 0) + 1; },
        appendChild(child) { child.parentNode = this; },
        querySelector() { return null; },
        querySelectorAll() { return []; }
    };
}

function mountTabs(optIn, mode, saved) {
    const ids = ['general', 'detection', 'recording'];
    const panels = ids.map(id => element({ 'data-tab': id }));
    const untagged = element();
    untagged.parentElement = { closest() { return null; } };
    const pageBody = element(optIn ? { 'data-ot-flat-simple': optIn === true ? '' : optIn } : {});
    const main = element();
    main.querySelector = sel => sel === '.page-body' ? pageBody : null;
    main.querySelectorAll = sel => {
        const one = /^\[data-tab="([^"]+)"\]$/.exec(sel);
        if (one) return panels.filter(p => p.getAttribute('data-tab') === one[1]);
        return sel === '[data-tab]' ? panels : sel === '.card:not([data-tab])' ? [untagged] : [];
    };
    const html = element(mode ? { 'data-od-ui': mode } : {});
    const nav = element();
    let buttons = [];
    Object.defineProperty(nav, 'innerHTML', { set(markup) {
        buttons = Array.from(markup.matchAll(/<button\b([^>]*)>/g), m => {
            const btn = element();
            for (const attr of m[1].matchAll(/([\w-]+)="([^"]*)"/g)) btn.setAttribute(attr[1], attr[2]);
            btn.parentNode = nav;
            return btn;
        });
    } });
    nav.querySelectorAll = () => buttons;
    nav.querySelector = () => null;
    const footer = element();
    footer.querySelector = () => element();
    const listeners = {};
    const document = {
        readyState: 'complete', body: element(), documentElement: html,
        createElement(tag) { return tag === 'nav' ? nav : element(); },
        querySelector(sel) { return sel === '.main-content' ? main : sel === '.footer-bar' ? footer : null; },
        createEvent() { return { initCustomEvent() {} }; },
        dispatchEvent() {}
    };
    let stored = saved;
    const window = {
        OT_TABS: ids.map(id => ({ id })),
        location: { pathname: '/surveillance.html', hash: '' },
        localStorage: { getItem() { return stored; }, setItem(k, v) { stored = v; } },
        getComputedStyle() { return { direction: 'ltr' }; },
        addEventListener(name, fn) { listeners[name] = fn; },
        scrollTo() { resets++; }
    };
    let resets = 0;
    vm.runInNewContext(read('shared/app-tabs.js'), { document, window });
    return {
        visible() {
            return ids.filter((id, i) => panels[i].getAttribute('hidden') === null)
                .concat(untagged.getAttribute('hidden') === null ? ['untagged'] : []);
        },
        setMode(next) {
            if (next) html.setAttribute('data-od-ui', next); else html.removeAttribute('data-od-ui');
            if (listeners['od:ui-mode']) listeners['od:ui-mode']();
        },
        click(id) { buttons.find(b => b.getAttribute('data-tab-target') === id).click(); },
        listens: () => !!listeners['od:ui-mode'],
        scrolled: id => panels[ids.indexOf(id)].scrolled || 0,
        resets: () => resets
    };
}

function surveillance(mode, optIn, stored) {
    const btn = { disabled: true, innerHTML: 'Apply', classes: new Set() };
    btn.classList = { toggle(c, on) { if (on) btn.classes.add(c); else btn.classes.delete(c); } };
    const toasts = [];
    const doc = {
        documentElement: { getAttribute: k => k === 'data-od-ui' ? mode : null },
        querySelector: sel => sel === '.page-body[data-ot-flat-simple]' && optIn
            ? { getAttribute: () => optIn === true ? '' : optIn } : null,
        getElementById: id => id === 'btnApply' ? btn : null,
        querySelectorAll: () => [], addEventListener() {}, readyState: 'loading', body: {}
    };
    const ctx = { document: doc, console: { warn() {}, log() {}, error() {} }, setTimeout() {}, clearTimeout() {},
        addEventListener() {}, location: { pathname: '/surveillance.html', search: '' },
        localStorage: { getItem: () => stored, setItem() {} },
        BYD: { i18n: { t: k => k }, utils: { toast: (m, kind) => toasts.push(kind) } } };
    ctx.window = ctx.globalThis = ctx;
    vm.createContext(ctx);
    vm.runInContext(read('shared/surveillance.js'), ctx);
    const s = ctx.BYD.surveillance;
    const posts = [];
    s._fetchJson = async (url, body) => { posts.push([url, plain(body)]); return {}; };
    s._postRequest = async (url, body) => { posts.push([url, plain(body)]); return { ok: s._failGeneric !== true, status: 500 }; };
    s._readJsonReply = async () => ({ success: true });
    for (const name of ['loadOemDashcam', '_pollOemDashcamUntilSettled', 'refetchQualityOptions',
        'reportCustomized', 'renderActiveEstimate', 'loadTodayCount']) s[name] = async () => {};
    s.config.oemSurveillanceMode = 'off';
    s.savedConfig = JSON.parse(JSON.stringify(s.config));
    // One unsaved edit on Detection, Recording and Dashcam; General stays clean.
    s.config.sensitivityLevel = 4;
    s.config.preRecordSeconds = 8;
    s.config.oemSurveillanceMode = 'continuous';
    return { s, btn, posts, toasts };
}

let passed = 0;
function test(name, fn) { return Promise.resolve(fn()).then(() => { passed++; console.log('PASS ' + name); }); }

(async () => {
    await test('a page that did not opt in keeps one tab per view in Simple', () => {
        const ui = mountTabs(false, 'simple', 'detection');
        assert.deepStrictEqual(ui.visible(), ['detection']);
        assert.strictEqual(ui.listens(), false);
    });
    await test('an opted-in page shows every panel in Simple and its CSS hides the tab strip', () => {
        const ui = mountTabs(true, 'simple', 'detection');
        assert.deepStrictEqual(ui.visible(), ['general', 'detection', 'recording', 'untagged']);
        const page = read('local/surveillance.html');
        assert.ok(page.includes('<div class="page-body" data-ot-flat-simple="always">'));
        assert.ok(page.includes('shared/one-page.css'));
        assert.ok(/html\[data-od-ui\] body\.ot-tabs-on \.bottom-tabs-track,[^{]*\{ display: none; \}/.test(read('shared/one-page.css')));
    });
    await test('a live switch to Advanced restores the remembered tab, and back to Simple shows all again', () => {
        const ui = mountTabs(true, 'simple', 'detection');
        ui.setMode('advanced');
        assert.deepStrictEqual(ui.visible(), ['detection']);
        ui.click('recording');
        assert.deepStrictEqual(ui.visible(), ['recording']);
        ui.setMode('simple');
        assert.deepStrictEqual(ui.visible(), ['general', 'detection', 'recording', 'untagged']);
        ui.setMode('');
        assert.deepStrictEqual(ui.visible(), ['recording']);
    });
    await test('an opted-in page opened in Advanced keeps its tabs', () => {
        assert.deepStrictEqual(mountTabs(true, 'advanced', 'general').visible(), ['general', 'untagged']);
    });
    await test('"always" keeps the one page in Advanced too, and classic gets its tabs back (Recording)', () => {
        const ui = mountTabs('always', 'simple', 'detection');
        const all = ['general', 'detection', 'recording', 'untagged'];
        assert.deepStrictEqual(ui.visible(), all);
        ui.setMode('advanced');
        assert.deepStrictEqual(ui.visible(), all);
        ui.setMode('');
        assert.deepStrictEqual(ui.visible(), ['detection']);
        assert.ok(read('local/recording.html').includes('<div class="page-body" data-ot-flat-simple="always">'));
    });
    await test('Apply follows any dirty tab in flat Simple, only the active tab elsewhere', () => {
        for (const [mode, optIn, enabled] of [['simple', true, true], ['advanced', true, false], ['advanced', 'always', true], ['simple', false, false], [null, 'always', false]]) {
            const { s, btn } = surveillance(mode, optIn, 'general');
            s.markChanged();
            assert.strictEqual(btn.disabled, !enabled, mode + ' opt-in=' + optIn);
            assert.strictEqual(btn.classes.has('has-changes'), enabled);
            assert.strictEqual(s.hasUnsavedChanges, true);
        }
    });
    await test('flat Simple Apply saves every dirty tab through its own endpoint, then is clean', async () => {
        const { s, btn, posts, toasts } = surveillance('simple', true, 'general');
        s.markChanged();
        await s.applySettings();
        // Recording sends only its changed value: no quality or lens-correction post for a pre-record edit.
        assert.deepStrictEqual(posts.map(p => p[0]), ['/api/oem-dashcam/config', '/api/surveillance/config',
            '/api/surveillance/config']);
        assert.deepStrictEqual(posts[0][1], { surveillanceMode: 'continuous' });
        assert.deepStrictEqual(posts[1][1], { preRecordSeconds: 8 });
        assert.deepStrictEqual(posts[2][1], { sensitivityLevel: 4 });
        assert.deepStrictEqual(plain(s._tabDirty()), { general: false, detection: false, recording: false, oem: false });
        assert.strictEqual(btn.disabled, true);
        assert.strictEqual(btn.classes.has('has-changes'), false);
        assert.deepStrictEqual(toasts, ['success']);
    });
    await test('a flat Simple save that fails on a later tab keeps that tab unsaved', async () => {
        const { s, btn, toasts } = surveillance('simple', true, 'general');
        s._failGeneric = true;
        s.markChanged();
        await s.applySettings();
        assert.strictEqual(s._tabDirty().detection, true);
        assert.strictEqual(s._tabDirty().recording, false);
        assert.strictEqual(s._skipSavedConfigSnapshot, false);
        assert.strictEqual(btn.disabled, false);
        assert.deepStrictEqual(toasts, ['error']);
    });
    await test('Advanced Apply still saves only the active tab', async () => {
        const { s, posts } = surveillance('advanced', true, 'detection');
        s.markChanged();
        await s.applySettings();
        assert.deepStrictEqual(posts, [['/api/surveillance/config', { sensitivityLevel: 4 }]]);
    });
    await test('flat Simple: a tab click scrolls to its section; Advanced still resets to the top', () => {
        const flat = mountTabs(true, 'simple', 'general');
        flat.click('recording');
        assert.strictEqual(flat.scrolled('recording'), 1);
        assert.strictEqual(flat.resets(), 0);
        const adv = mountTabs(true, 'advanced', 'general');
        adv.click('recording');
        assert.strictEqual(adv.scrolled('recording'), 0);
        assert.strictEqual(adv.resets(), 1);
    });
    await test('an edit made while flat Simple Apply runs stays unsaved', async () => {
        const { s } = surveillance('simple', true, 'general');
        const fetchJson = s._fetchJson;
        s._fetchJson = async (url, body) => { s.config.deterrentCooldownSeconds = 99; return fetchJson(url, body); };
        s.markChanged();
        await s.applySettings();
        assert.strictEqual(s._tabDirty().general, true);
        assert.strictEqual(s._tabDirty().detection, false);
    });
    await test('Advanced Apply on Detection keeps the other tabs\' pending edits unsaved', async () => {
        const { s } = surveillance('advanced', true, 'detection');
        s.markChanged();
        await s.applySettings();
        assert.deepStrictEqual(plain(s._tabDirty()), { general: false, detection: false, recording: true, oem: true });
    });
    await test('Recording Apply sends only the changed values, each to its own endpoint', async () => {
        const { s, posts } = surveillance('advanced', true, 'recording');
        s.config.preRecordSeconds = s.savedConfig.preRecordSeconds;
        s.config.recordingCodec = 'H265';
        s.config.rectifyStrength = 40;
        s.markChanged();
        await s.applySettings();
        assert.deepStrictEqual(posts, [['/api/settings/quality', { recordingCodec: 'H265' }],
            ['/api/settings/unified', { section: 'recording', data: { rectifyStrength: 40 } }]]);
        assert.strictEqual(s._tabDirty().recording, false);
    });
    await test('Recording Apply does not resend shared values it did not change', async () => {
        const { s, posts } = surveillance('advanced', true, 'recording');
        // The dashcam page set a 5-minute clip after this page loaded; only pre-record was edited here.
        s.savedConfig.segmentDurationMinutes = s.config.segmentDurationMinutes;
        s.markChanged();
        await s.applySettings();
        assert.deepStrictEqual(posts, [['/api/surveillance/config', { preRecordSeconds: 8 }]]);
    });
    // Every write goes through _writeJson: record it, and refuse it when asked.
    const deterrent = async (mode, config, value, refuse) => {
        const { s } = surveillance(mode, 'always', 'general');
        const sent = [];
        Object.assign(s.config, config);
        s.savedConfig = plain(s.config);
        s._writeJson = (url, body) => { sent.push(plain(body)); return refuse ? Promise.reject(new Error('no')) : Promise.resolve({}); };
        s.chooseDeterrent(value);
        await new Promise(setImmediate);
        return { sent, now: [s.config.deterrentAction, s.config.deterrentTrigger] };
    };
    await test('Simple: lights or horn are saved with the people-only trigger, in one request', async () => {
        const fresh = { deterrentAction: 'silent', deterrentTrigger: 'any', detectPerson: true };
        assert.deepStrictEqual((await deterrent('simple', fresh, 'find_car')).sent, [{ deterrentAction: 'find_car', deterrentTrigger: 'person' }]);
        assert.deepStrictEqual((await deterrent('simple', fresh, 'silent')).sent, [{ deterrentAction: 'silent' }]);
        assert.deepStrictEqual((await deterrent('simple', fresh, 'find_car', true)).now, ['silent', 'any']);
        // A trigger picked in Advanced stays; with people not detected, "person" would never fire.
        for (const [mode, change] of [['advanced', {}], ['simple', { deterrentTrigger: 'person_or_vehicle' }], ['simple', { detectPerson: false }]]) {
            assert.deepStrictEqual((await deterrent(mode, Object.assign({}, fresh, change), 'flash_lights')).sent, [{ deterrentAction: 'flash_lights' }]);
        }
    });
    await test('What stops Sentry while parked', () => {
        const { s } = surveillance('simple', 'always', 'general');
        const block = (config, camera) => { Object.assign(s.config, { operatingMode: 'onAndOff', di5ParkedKeepAlive: false, byd100fParkedSentrySupported: false, byd100fParkedSentry: false }, config); s._cameraMode = camera || null; return s._parkedBlock(); };
        assert.strictEqual(block({}), '');
        assert.strictEqual(block({ operatingMode: 'onOnly' }, 'dilink5'), 'stop');
        assert.strictEqual(block({}, 'dilink5'), 'power');
        assert.strictEqual(block({ di5ParkedKeepAlive: true }, 'dilink5'), '');
        assert.strictEqual(block({ byd100fParkedSentrySupported: true }), 'cameras');
        assert.strictEqual(block({ byd100fParkedSentrySupported: true, byd100fParkedSentry: true }), '');
    });
    console.log(passed + '/16 one-page tab tests passed');
})().catch((e) => { console.error(e); process.exit(1); });
