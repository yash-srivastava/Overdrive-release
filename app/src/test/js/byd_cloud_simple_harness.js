'use strict';

// Run with: node app/src/test/js/byd_cloud_simple_harness.js
// The new interface's BYD Cloud page on the real scripts: nothing shown or sent before the car has answered, a sign-in
// is sent once and never for another account than the one on the screen, and no answer is not called a failure.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const web = p => fs.readFileSync(path.join(__dirname, '../../main/assets/web', p), 'utf8');
const html = web('local/byd-cloud.html'), simpleJs = web('shared/byd-cloud-simple.js');
const src = web('shared/surveillance.js') + '\n' + simpleJs;
const en = JSON.parse(web('i18n/en.json')), T = en.byd_cloud.simple;

function el(tag) {
    const cls = new Set(), attr = {};
    const e = {
        tagName: String(tag || 'div').toUpperCase(), children: [], parentNode: null, value: '', checked: false, disabled: false, type: '', style: {}, dataset: {}, on: {}, _text: '', _html: '',
        get className() { return [...cls].join(' '); }, set className(v) { cls.clear(); String(v).split(/\s+/).filter(Boolean).forEach(c => cls.add(c)); },
        writes: 0, get textContent() { return e._text + e.children.map(c => c.textContent).join(''); }, set textContent(v) { e.writes++; e._text = String(v); e.children = []; },
        get innerHTML() { return e._html; }, set innerHTML(v) { e._html = v; e._text = ''; e.children = []; },
        classList: { add: c => cls.add(c), remove: c => cls.delete(c), contains: c => cls.has(c), toggle(c, v) { if (v) cls.add(c); else cls.delete(c); } },
        appendChild(c) { c.parentNode = e; e.children.push(c); return c; }, insertBefore(c) { return e.appendChild(c); },
        setAttribute(k, v) { attr[k] = v; }, getAttribute: k => attr[k] || null, addEventListener(n, f) { (e.on[n] = e.on[n] || []).push(f); },
        querySelector: () => null, querySelectorAll: () => [], closest: () => null, focus() { e.focused = true; }
    };
    return e;
}

const NONE = { configured: false, verified: false, username: '', vin: '', countryCode: 'GB', region: 'eu', signedOutElsewhere: false, cloudPush: { lastMessageAge: -1, cloudDataMerge: false } };
const SET = { configured: true, verified: true, username: 'car@example.com', vin: 'VIN1', countryCode: 'FR', region: 'eu', signedOutElsewhere: false, cloudPush: { lastMessageAge: 40, lockState: 'locked', socPercent: 72, cloudDataMerge: false } };
const copy = o => JSON.parse(JSON.stringify(o));
const wait = ms => new Promise(r => setTimeout(r, ms || 4));

/** The page against a car: car.status and car.<post> are an object, 'offline', 'timeout', 'never', or a function. */
async function open(status, o) {
    o = o || {};
    const els = {}, docOn = {}, winOn = {};
    const env = { car: Object.assign({ status, key: true }, o.car), ui: 'ui' in o ? o.ui : 'simple', answer: true, asked: [], toasts: [], calls: [], later: 0 };
    const $ = env.$ = id => (els[id] = els[id] || el());
    for (const m of html.matchAll(/<(\w+)([^>]*?) id="(b[yc][A-Za-z0-9]+)"([^>]*)>/g)) {
        const all = m[2] + m[4], n = els[m[3]] = el(m[1]);
        n.className = (/class="([^"]*)"/.exec(all) || [])[1] || ''; n.type = (/type="([^"]*)"/.exec(all) || [])[1] || ''; n.disabled = / disabled/.test(all);
    }
    const look = k => k.split('.').reduce((n, p) => (n == null ? n : n[p]), en);
    const BYD = {
        i18n: { t: (k, v) => { const s = look(k); assert.ok(s != null || !k.startsWith('byd_cloud.simple.'), 'text exists: ' + k); return Object.keys(v || {}).reduce((x, n) => x.split('{' + n + '}').join(v[n]), String(s == null ? k : s)); }, getLang: () => 'en', onChange(f) { env.lang = f; } },
        core: { toast: (m, t) => env.toasts.push(m) }, utils: { confirmDialog: async q => { env.asked.push(q); if (env.during) env.during(); return env.answer; } }
    };
    const document = { hidden: false, body: el(), readyState: 'complete', querySelector: () => null, querySelectorAll: () => [], createElement: el, createTextNode: t => { const n = el('#text'); n.textContent = t; return n; },
        getElementById: id => (id === 'odAdvHere' || !(id in els) ? null : els[id]), addEventListener: (n, f) => { (docOn[n] = docOn[n] || []).push(f); },
        documentElement: { getAttribute: n => (n === 'data-od-ui' ? env.ui || null : null) } };
    const box = { document, BYD, console: { log() {}, warn() {}, error() {} }, clearTimeout, setTimeout: (f, ms) => setTimeout(f, ms === 60000 ? 15 : ms), setInterval: () => 0, performance: { now: () => performance.now() + env.later }, clearInterval() {}, scrollTo() {},
        location: { hash: '', search: '' }, localStorage: { getItem: () => null, setItem() {} }, addEventListener: (n, f) => { winOn[n] = f; },
        fetch: async (url, options) => {
            const name = url.split('/').pop(), post = options && options.method === 'POST';
            env.calls.push(post ? { post: name, body: JSON.parse(options.body) } : { get: name });
            let a = name === 'cloud-status' ? { success: true, localRemoteKey: env.car.key } : env.car[name];
            if (typeof a === 'function') a = a(post ? JSON.parse(options.body) : null);
            a = await a;
            if (a === 'never') return new Promise(() => {});
            if (a === 'offline') throw new TypeError('Failed to fetch');
            if (a === 'timeout') a = { _status: 0, code: 'timeout', error: 'late' };
            return { ok: true, json: async () => copy(name === 'status' ? { success: true, status: a } : a) };
        } };
    box.window = box.globalThis = box;
    vm.runInContext(src, vm.createContext(box));
    const C = box.BydCloud;
    ['updateDeterrentUI', 'applyDi5CloudKeepAliveUI'].forEach(n => { box.BYD.surveillance[n] = () => {}; });
    box.BydCloudSimple.start(await C.loadStatus());
    await wait();
    env.C = C;
    env.seen = () => ['bcWait', 'bcFail', 'bcChoice', 'bcHow', 'bcForm', 'bcAct', 'bcSecond', 'bcRows', 'bcDetails'].filter(id => !$(id).classList.contains('ts-off')).map(s => s.slice(2)).filter(s => !(s === 'Details' && env.ui === 'simple')).join(' ');
    env.off = id => $(id).classList.contains('ts-off');
    env.tap = async id => { if (!$(id).disabled) ($(id).on.click || []).forEach(f => f()); await wait(); };
    env.type = async v => { for (const k of Object.keys(v)) { $('bc' + k).value = v[k]; ($('bc' + k).on.input || []).forEach(f => f()); } await wait(); };
    env.posts = n => env.calls.filter(c => c.post && (!n || c.post === n));
    env.reads = () => env.calls.filter(c => c.get === 'status').length;
    env.text = id => $(id).textContent;
    env.mode = async ui => { env.ui = ui; winOn['od:ui-mode'](); await wait(); };
    env.shown = async () => { (docOn.visibilitychange || []).forEach(f => f()); await wait(); };
    return env;
}
const FULL = { Country: 'FR', Email: 'new@example.com', Password: 'pw', Pin: '1234' };
/** A car without an account, on the filled form of a second one. */
async function form(setup, o) {
    const p = await open(copy(NONE), Object.assign({ car: { setup } }, o));
    await p.tap('bcPickSecond'); await p.tap('bcHowDone'); await p.type(FULL);
    return p;
}

(async () => {
    // app-tabs.js would hide every card when classic was last on another tab.
    assert.ok(/class="page-body" data-ot-flat-simple="always"/.test(html));

    // Before the car has answered: neither "no account" nor an account. An unread car is not one without an account.
    let p;
    assert.ok(!/class="[^"]*ts-off[^"]*" id="bcWait"/.test(html));
    for (const id of ['bcFail', 'bcChoice', 'bcGains', 'bcHow', 'bcMain', 'bcSecond', 'bcRows', 'bcDetails']) assert.ok(new RegExp('ts-off" id="' + id + '"').test(html), id + ' waits for the car');
    p = await open('offline');
    assert.strictEqual(p.seen(), 'Fail');
    await p.tap('bcReload'); assert.strictEqual(p.seen(), 'Fail');
    p.car.status = SET; await p.tap('bcReload');
    assert.strictEqual(p.seen(), 'Rows');

    // The states of the card.
    assert.strictEqual(p.text('bcTitle'), T.title_ok); assert.strictEqual(p.text('bcAccount'), 'car@example.com');
    p = await open(Object.assign(copy(SET), { signedOutElsewhere: true }));
    assert.strictEqual(p.seen(), 'Act Second Rows'); assert.strictEqual(p.text('bcTitle'), T.title_out); assert.ok(p.off('bcLights'));
    p = await open(Object.assign(copy(SET), { verified: false }));
    assert.strictEqual(p.seen(), 'Act Rows'); assert.strictEqual(p.text('bcTitle'), T.title_saved); assert.ok(p.off('bcLights') && !p.off('bcRetry') && p.off('bcChange'));
    p = await open(copy(NONE), { car: { key: false } });
    assert.strictEqual(p.seen(), 'Choice'); assert.strictEqual(p.text('bcGain4'), T.gain_keys);
    p = await open(copy(NONE));
    assert.strictEqual(p.text('bcGain4'), T.gain_backup);

    // The consequence for the phone's BYD app is on the form of each choice, and no country is assumed.
    await p.tap('bcPickOwn');
    assert.strictEqual(p.seen(), 'Form'); assert.strictEqual(p.text('bcPhone'), T.phone_out); assert.strictEqual(p.$('bcCountry').value, '');
    await p.tap('bcBack'); await p.tap('bcPickSecond');
    assert.strictEqual(p.seen(), 'How'); await p.tap('bcHowDone');
    assert.strictEqual(p.text('bcPhone'), T.phone_out_own);

    // Connect waits for the four fields, with a PIN of 4 to 6 digits.
    for (const miss of Object.keys(FULL)) { await p.type(Object.assign({}, FULL, { [miss]: '' })); assert.ok(p.$('bcGo').disabled, 'without ' + miss); }
    for (const pin of ['123', '1234567', '12a4']) { await p.type(Object.assign({}, FULL, { Pin: pin })); assert.ok(p.$('bcGo').disabled, pin); }
    await p.type(FULL); assert.ok(!p.$('bcGo').disabled);
    await p.type({ Country: 'CN' }); assert.strictEqual(p.text('bcEmailLabel'), T.phone);

    // One sign-in, everything off meanwhile, and the secrets gone after it.
    let end; p = await form(() => new Promise(r => { end = r; }), {});
    await p.tap('bcGo'); await p.tap('bcGo');
    assert.strictEqual(p.posts('setup').length, 1); assert.strictEqual(p.text('bcGo'), T.connecting);
    assert.ok(['bcGo', 'bcEmail', 'bcPassword', 'bcPin', 'bcCountry'].every(i => p.$(i).disabled));
    assert.deepStrictEqual(p.posts('setup')[0].body, { username: 'new@example.com', countryCode: 'FR', region: 'eu', language: 'fr', password: 'pw', controlPin: '1234' });
    p.car.status = 'offline'; end({ success: true, vin: 'VIN2' }); await wait();
    assert.strictEqual(p.seen(), 'Rows', 'the reply stands when the read after it fails'); assert.strictEqual(p.text('bcAccount'), 'new@example.com');
    assert.strictEqual(p.$('bcPassword').value + p.$('bcPin').value, '');

    // Each refusal keeps what was typed but what was refused, with the server's words for the reasons we have none for.
    for (const [reason, line, left] of [['signin', T.err_signin, ['', '1234']], ['pin_rejected', T.err_pin_rejected, ['pw', '']], ['no_car', T.err_no_car, ['pw', '1234']], ['no_answer', T.err_no_answer, ['pw', '1234']], ['car_list', 'Server text', ['pw', '1234']], ['busy', 'Server text', ['pw', '1234']]]) {
        p = await form({ success: false, reason, error: 'Server text' }); await p.tap('bcGo');
        assert.strictEqual(p.text('bcNote'), line); assert.strictEqual(p.seen(), 'Form');
        assert.deepStrictEqual([p.$('bcEmail').value, p.$('bcPassword').value, p.$('bcPin').value], ['new@example.com'].concat(left));
        assert.strictEqual(p.$('bcGo').disabled, left.includes('')); assert.strictEqual(p.text('bcGo'), T.try_again);
    }

    // No answer: unknown, so nothing is sent again, only read.
    for (const none of ['timeout', 'offline', 'never', { success: false, code: 'car_unreachable', error: 'x' }]) {
        p = await form(none); await p.tap('bcGo'); await wait(30);
        assert.strictEqual(p.text('bcNote'), T.err_time, none); assert.strictEqual(p.text('bcGo'), T.check);
        await p.tap('bcGo'); assert.strictEqual(p.text('bcGo'), T.check, 'the car may still be at it'); assert.strictEqual(p.toasts.pop(), T.err_time);
        p.later = 90000; await p.tap('bcGo'); assert.strictEqual(p.text('bcNote'), T.err_not_yet); assert.strictEqual(p.posts('setup').length, 1);
        p = await form(none); await p.tap('bcGo'); await wait(30);
        p.car.status = Object.assign(copy(SET), { username: 'New@example.com' }); await p.tap('bcGo');
        assert.strictEqual(p.seen(), 'Rows'); assert.strictEqual(p.posts('setup').length, 1);
    }

    p = await form('timeout'); await p.tap('bcGo'); p.car.status = Object.assign(copy(SET), { username: 'else@example.com' }); await p.tap('bcGo'); assert.strictEqual(p.text('bcNote'), T.err_time, 'still waiting for this one');

    // A change: empty means the saved one, for the same account only.
    const change = async setup => { const q = await open(copy(SET), { car: { setup } }); await q.tap('bcChange'); return q; };
    p = await change({ success: false, reason: 'pin_rejected', error: 'x' });
    assert.deepStrictEqual([p.$('bcEmail').value, p.$('bcCountry').value, p.$('bcGo').disabled], ['car@example.com', 'FR', false]);
    await p.type({ Email: 'other@example.com' }); assert.ok(p.$('bcGo').disabled, 'another account needs its own password and PIN');
    assert.strictEqual(p.text('bcPhone'), T.phone_out_if);
    await p.type({ Email: 'car@example.com', Pin: '9999' }); await p.tap('bcGo');
    assert.deepStrictEqual(p.posts('setup')[0].body, { username: 'car@example.com', countryCode: 'FR', region: 'eu', language: 'fr', controlPin: '9999' });
    assert.strictEqual(p.text('bcNote'), T.err_pin_rejected + ' ' + T.kept); assert.ok(p.$('bcGo').disabled, 'the refused PIN is asked again');
    p.car.status = Object.assign(copy(SET), { signedOutElsewhere: true }); await p.shown(); assert.strictEqual(p.text('bcNote'), T.err_pin_rejected + ' ' + T.kept, 'back from the BYD app');
    p = await change({ success: false, reason: 'signin', error: 'x' }); await p.tap('bcGo'); assert.ok(p.$('bcGo').disabled, 'the saved password no longer works');
    p = await change('timeout'); await p.type({ Password: 'n' }); await p.tap('bcGo'); await p.tap('bcGo'); assert.strictEqual(p.seen(), 'Form'); p.lang(); assert.strictEqual(p.text('bcNote'), T.err_time);
    p.later = 90000; await p.tap('bcGo');
    assert.strictEqual(p.seen(), 'Rows'); assert.strictEqual(p.text('bcLightsNote'), T.unsure, 'the same account proves nothing');
    // Changed elsewhere since the form was opened, or the car can't be read: nothing is sent.
    p = await change({ success: true }); p.car.status = Object.assign(copy(SET), { username: 'else@example.com' }); await p.tap('bcGo');
    assert.strictEqual(p.posts().length, 0); assert.strictEqual(p.toasts.pop(), T.changed); assert.strictEqual(p.text('bcAccount'), 'else@example.com');
    p = await form({ success: true }); p.car.status = SET; await p.tap('bcGo'); assert.strictEqual(p.posts().length, 0, 'an account set up elsewhere is not replaced');
    p = await change({ success: true }); p.car.status = 'offline'; await p.tap('bcGo');
    assert.strictEqual(p.posts().length, 0); assert.strictEqual(p.toasts.pop(), T.unreachable); assert.strictEqual(p.seen(), 'Form');

    // Sign in again and Disconnect: asked, read again after the yes, and only claimed when done.
    const OUT = Object.assign(copy(SET), { signedOutElsewhere: true });
    p = await open(copy(OUT), { car: { 'signin-again': { success: false, reason: 'no_answer', error: 'x' }, clear: 'timeout' } });
    p.answer = false; await p.tap('bcAct'); await p.tap('bcOff'); assert.strictEqual(p.posts().length, 0); assert.strictEqual(p.asked.length, 2); assert.ok(p.asked[1].danger);
    p.answer = true; await p.tap('bcAct');
    assert.strictEqual(p.text('bcTitle'), T.title_out); assert.strictEqual(p.text('bcNote'), T.err_again);
    await p.tap('bcOff'); assert.strictEqual(p.toasts.pop(), T.unreachable); assert.ok(p.seen().includes('Rows'));
    p.car['signin-again'] = () => { p.car.status = copy(SET); return { success: true }; }; await p.tap('bcAct');
    assert.strictEqual(p.text('bcTitle'), T.title_ok); assert.ok(p.off('bcNote'));
    p.during = () => { p.car.status = Object.assign(copy(SET), { username: 'else@example.com' }); };
    const before = p.posts('clear').length; await p.tap('bcOff'); assert.strictEqual(p.posts('clear').length, before, 'a yes for one account does not remove another');
    p.during = null; p.car.clear = () => { p.car.status = 'offline'; return { success: true }; }; await p.tap('bcOff');
    assert.strictEqual(p.seen(), 'Choice', 'removed, also when the read after it fails');
    p = await open(copy(OUT), { car: { 'signin-again': { success: true } } });
    p.during = () => { p.car.status = copy(SET); }; await p.tap('bcAct'); assert.strictEqual(p.posts().length, 0, 'already signed in again elsewhere');

    // The lights say what the car confirmed.
    p = await open(copy(SET), { car: { test: { success: false, error: 'Asleep' } }, ui: 'advanced' });
    await p.tap('bcFlash'); assert.strictEqual(p.text('bcLightsNote'), T.lights_no + 'Asleep');
    p.car.test = { success: true }; await p.tap('bcFlash'); assert.strictEqual(p.text('bcLightsNote'), T.lights_ok); assert.deepStrictEqual(p.posts('test')[0].body, { action: 'flash_lights' });
    p.car.test = () => { p.car.status = copy(OUT); return { success: false }; }; await p.tap('bcFlash'); assert.strictEqual(p.text('bcTitle'), T.title_out); assert.ok(p.off('bcLightsNote'));
    p.car['signin-again'] = () => { p.car.status = copy(SET); return { success: true }; }; await p.tap('bcAct');
    assert.strictEqual(p.text('bcTitle'), T.title_ok); assert.ok(p.off('bcLightsNote'), 'said of the session before');

    // What was said goes with the state it was about, and with its language.
    p = await open(copy(OUT), { car: { 'signin-again': 'timeout' } });
    await p.tap('bcAct'); assert.strictEqual(p.text('bcNote'), T.err_again_time);
    await p.shown(); assert.strictEqual(p.text('bcNote'), T.err_again_time);
    // No second sign-in on top of it: the button only checks, until the car is signed in or the time is up.
    assert.strictEqual(p.text('bcAct'), T.check); assert.ok(p.off('bcSecond') && ['bcChange', 'bcOff'].every(i => p.$(i).disabled));
    await p.tap('bcAct'); await p.tap('bcOff'); assert.strictEqual(p.posts().length, 1); assert.strictEqual(p.toasts.pop(), T.err_again_time);
    p.car.status = copy(SET); await p.tap('bcAct'); assert.strictEqual(p.text('bcTitle'), T.title_ok); assert.ok(p.off('bcNote') && p.off('bcAct'));
    // Another sign-in is running: this one was refused, nothing of it is still under way.
    const RUNNING = { success: false, reason: 'in_progress', error: 'Already running' };
    p = await open(copy(OUT), { car: { 'signin-again': RUNNING } });
    await p.tap('bcAct'); assert.strictEqual(p.text('bcNote'), 'Already running'); assert.strictEqual(p.text('bcAct'), T.again_yes);
    p = await change(RUNNING); await p.tap('bcGo'); assert.strictEqual(p.text('bcNote'), 'Already running'); assert.ok(!p.$('bcGo').disabled);
    // Refused after BYD took the sign-in: the car has signed its account in again.
    p = await open(copy(OUT), { car: { setup: () => { p.car.status = copy(SET); return { success: false, reason: 'pin_rejected', error: 'x' }; } } });
    await p.tap('bcSecondRow'); await p.tap('bcHowDone'); await p.type({ Country: 'FR', Email: 'me@example.com', Password: 'pw', Pin: '1234' });
    await p.tap('bcGo'); await p.tap('bcBack'); assert.strictEqual(p.text('bcTitle'), T.title_ok);
    p = await open(copy(OUT));
    p.car.status = copy(SET); await p.shown();
    p.car.test = { success: true }; await p.tap('bcFlash'); assert.ok(!p.off('bcLightsNote')); p.lang(); assert.ok(p.off('bcLightsNote'));
    await p.tap('bcFlash'); p.car.status = Object.assign(copy(SET), { username: 'else@example.com' }); await p.shown(); assert.ok(p.off('bcLightsNote'), 'said of another account');

    p.car.status = copy(SET); await p.shown(); await p.tap('bcFlash'); await p.mode(''); p.car.status = copy(OUT); await p.C.loadStatus(); await p.mode('simple'); assert.ok(p.off('bcLightsNote'), 'signed out while classic was shown');

    // Saved details that never worked: the words of their country, and what BYD refused is asked for.
    const SAVED = Object.assign(copy(SET), { verified: false, countryCode: 'CN' });
    p = await open(copy(SAVED), { car: { setup: { success: false, reason: 'signin', error: 'x' } } });
    await p.tap('bcAct'); assert.strictEqual(p.text('bcPhone'), T.phone_out_if, 'the same sign-in as the retry row'); await p.tap('bcBack');
    await p.tap('bcRetry'); assert.strictEqual(p.text('bcNote'), T.err_signin_phone);
    await p.tap('bcAct'); assert.strictEqual(p.seen(), 'Form'); assert.ok(p.$('bcGo').disabled);
    await p.type({ Password: 'n' }); assert.ok(!p.$('bcGo').disabled);
    await p.tap('bcBack'); await p.tap('bcAct'); assert.ok(!p.$('bcGo').disabled, 'Back starts over');
    await p.tap('bcBack'); await p.tap('bcRetry'); p.car.status = Object.assign(copy(SAVED), { username: '139' }); await p.shown(); await p.tap('bcAct'); assert.ok(!p.$('bcGo').disabled, 'refused for another account');
    p = await open(copy(SAVED), { car: { setup: 'timeout' } }); await p.tap('bcRetry'); p.car.status = Object.assign(copy(SAVED), { username: '139' }); await p.tap('bcAct');
    assert.strictEqual(p.text('bcNote'), T.err_time, 'still waiting, on the card too');
    // Saving the account another device has now signs that one out: said, and asked.
    p = await open(copy(OUT), { car: { setup: { success: true, vin: 'VIN1' } } });
    await p.tap('bcChange'); assert.strictEqual(p.text('bcPhone'), T.phone_out);
    p.answer = false; await p.tap('bcGo'); assert.strictEqual(p.asked[0].title, T.again_title); assert.strictEqual(p.posts().length, 0);
    p.answer = true; await p.tap('bcGo'); assert.strictEqual(p.posts('setup').length, 1);
    p = await change({ success: true }); p.car.status = copy(OUT); p.answer = false; await p.tap('bcGo');
    assert.strictEqual(p.asked.length, 1, 'taken since the form was opened'); assert.strictEqual(p.posts().length, 0);
    assert.ok(/id="bcRetry"[\s\S]*?simple\.phone_out_if[\s\S]*?<\/button>/.test(html), 'the retry row says it too');

    // No answer holds after Back: "Check again" is the only action, on the form and on the card.
    p = await open(copy(SET), { car: { setup: 'timeout' } });
    await p.tap('bcChange'); await p.tap('bcGo'); await p.tap('bcBack');
    assert.strictEqual(p.seen(), 'Act Rows'); assert.strictEqual(p.text('bcAct'), T.check); assert.strictEqual(p.text('bcNote'), T.err_time);
    assert.ok(['bcChange', 'bcOff', 'bcFlash', 'bcMerge'].every(i => p.$(i).disabled));
    await p.tap('bcChange'); await p.tap('bcOff'); await p.tap('bcFlash'); await p.tap('bcAct');
    assert.strictEqual(p.posts().length, 1); assert.strictEqual(p.asked.length, 0); assert.strictEqual(p.toasts.pop(), T.err_time);
    p.later = 90000; await p.tap('bcAct'); assert.strictEqual(p.text('bcLightsNote'), T.unsure); assert.ok(!p.$('bcChange').disabled && !p.$('bcOff').disabled);
    p = await open(copy(SAVED), { car: { setup: 'timeout' } });
    await p.tap('bcRetry'); await p.tap('bcRetry'); await p.tap('bcOff'); assert.strictEqual(p.posts().length, 1); assert.ok(p.$('bcOff').disabled);
    p = await form('timeout'); await p.tap('bcGo'); await p.tap('bcBack');
    assert.strictEqual(p.seen(), 'Act', 'no account to choose or remove yet'); assert.strictEqual(p.text('bcTitle'), T.title_form);
    p.later = 90000; await p.tap('bcAct'); assert.strictEqual(p.seen(), 'Choice'); assert.strictEqual(p.toasts.pop(), T.err_not_yet);
    // The change that got no answer and did not happen leaves the old account, and says so.
    p = await open(copy(SET), { car: { setup: 'timeout' } });
    await p.tap('bcChange'); await p.type({ Email: 'other@example.com', Password: 'pw', Pin: '1234' }); await p.tap('bcGo');
    p.later = 90000; await p.tap('bcGo'); assert.strictEqual(p.text('bcNote'), T.err_not_yet + ' ' + T.kept);

    // The same when the account is signed out elsewhere, or removed, where the lights row is not shown.
    p = await open(copy(OUT), { car: { setup: 'timeout' } });
    await p.tap('bcChange'); await p.tap('bcGo'); assert.ok(p.$('bcForm').classList.contains('is-busy'), 'locked fields look locked');
    p.later = 90000; await p.tap('bcGo'); assert.strictEqual(p.text('bcNote'), T.err_not_yet + ' ' + T.kept); assert.ok(!p.$('bcChange').disabled);
    p = await open(copy(SET), { car: { setup: 'timeout' } });
    await p.tap('bcChange'); await p.tap('bcGo'); p.car.status = copy(NONE); p.later = 90000; await p.tap('bcGo'); assert.strictEqual(p.seen(), 'Choice'); assert.strictEqual(p.toasts.pop(), T.err_not_yet);
    // What was said of one account is not said of the one classic put in its place.
    p = await open(copy(SET), { car: { test: { success: true } } });
    await p.tap('bcFlash'); await p.mode(''); p.car.status = Object.assign(copy(SET), { username: 'else@example.com' }); await p.C.loadStatus(); await p.mode('simple'); assert.ok(p.off('bcLightsNote'));
    await p.tap('bcFlash'); await p.mode('advanced'); assert.ok(!p.off('bcLightsNote'), 'kept between Simple and Advanced');
    // The tapped button is off or gone: focus goes to the title. A refused removal keeps the account and says why.
    p = await form({ success: false, reason: 'pin_rejected', error: 'x' }); p.$('bcTitle').focused = false; await p.tap('bcGo'); assert.ok(p.$('bcTitle').focused);
    p = await open(copy(OUT), { car: { 'signin-again': () => { p.car.status = copy(SET); return { success: true }; } } }); await p.tap('bcAct'); assert.ok(p.$('bcTitle').focused);
    p = await open(copy(SET), { car: { clear: { success: false, error: 'Not removed' } } }); await p.tap('bcOff'); assert.strictEqual(p.toasts.pop(), 'Not removed'); assert.strictEqual(p.seen(), 'Rows');
    p.car.clear = () => { p.car.status = copy(NONE); return { success: true }; }; await p.tap('bcOff'); assert.ok(p.$('bcChoiceTitle').focused);

    // "Sign in again" refused for the saved password: the form asks for the new one.
    p = await open(copy(OUT), { car: { 'signin-again': { success: false, reason: 'signin', error: 'x' } } });
    await p.tap('bcAct'); assert.strictEqual(p.text('bcNote'), T.err_signin); assert.strictEqual(p.text('bcAct'), T.check_details);
    await p.tap('bcAct'); assert.strictEqual(p.seen(), 'Form'); assert.ok(p.$('bcGo').disabled); assert.strictEqual(p.posts().length, 1);

    // A live region is written only when what it says changes.
    p = await form({ success: false, reason: 'no_car' }); await p.tap('bcGo');
    const said = p.$('bcNote').children[0], written = p.$('bcTitle').writes;
    await p.type({ Pin: '12345' }); assert.strictEqual(p.$('bcNote').children[0], said); assert.strictEqual(p.$('bcTitle').writes, written);

    // Reached from "how", the field says which account to type, also when one is already saved.
    p = await open(copy(OUT)); await p.tap('bcSecondRow'); await p.tap('bcHowDone'); assert.strictEqual(p.text('bcEmailHint'), T.second_hint);
    // A new language still says why a field is asked again.
    p = await form({ success: false, reason: 'pin_rejected', error: 'x' }); await p.tap('bcGo'); p.lang(); assert.strictEqual(p.text('bcNote'), T.err_pin_rejected);
    assert.ok(/id="bcPassword"[^>]* data-screenshot-private/.test(html));

    // A row held while an answer is awaited looks held.
    assert.ok(/\.bc-btn:disabled \{ opacity: 0\.5;/.test(html));
    // Chrome 58 has no :focus-visible: the ring must not depend on it.
    assert.ok(/\.bc-btn:focus, \.bc-tile:focus \{ outline: 2px/.test(html));

    // Classic was filled with the account that is removed.
    p = await open(copy(SET), { car: { clear: () => { p.car.status = copy(NONE); return { success: true }; } } });
    p.$('bydEmail').value = 'car@example.com'; await p.tap('bcOff'); assert.strictEqual(p.$('bydEmail').value, '');

    // Advanced: the switch goes back to what the car holds, unknown is not "none".
    p = await open(copy(SET), { ui: 'advanced', car: { settings: { success: false, error: 'Not saved' } } });
    assert.strictEqual(p.text('bcAge'), '40s ago'); assert.strictEqual(p.text('bcNews'), 'Locked · Battery 72%'); assert.strictEqual(p.text('bcServer'), '🇪🇺 Europe');
    const flip = async v => { p.$('bcMerge').checked = v; p.$('bcMerge').on.change.forEach(f => f()); await wait(); };
    await flip(true); assert.strictEqual(p.$('bcMerge').checked, false); assert.strictEqual(p.toasts.pop(), 'Not saved');
    p.car.settings = () => { p.car.status = 'offline'; return { success: true }; }; await flip(true); assert.strictEqual(p.$('bcMerge').checked, true);
    p.car.settings = 'never'; p.car.status = copy(SET); await p.shown(); p.$('bcMerge').checked = true; p.$('bcMerge').on.change.forEach(f => f());
    assert.ok(p.$('bcMerge').checked && p.$('bcMerge').disabled, 'the tap stays on the screen while it is sent'); await wait(30); assert.strictEqual(p.$('bcMerge').checked, false);
    p = await open(Object.assign(copy(SET), { cloudPush: {} }), { ui: 'advanced' });
    assert.strictEqual(p.text('bcAge'), T.news_none); assert.ok(p.$('bcMerge').disabled);

    // Classic: nothing drawn, nothing read, and the page follows the switch both ways.
    p = await open(copy(SET), { ui: '' });
    const reads = p.reads(); await p.shown(); assert.strictEqual(p.reads(), reads); assert.strictEqual(p.text('bcTitle'), '');
    await p.mode('simple'); assert.strictEqual(p.text('bcTitle'), T.title_ok);
    await p.shown(); assert.strictEqual(p.reads(), reads + 1);

    // Every text of the page is used.
    const used = new Set([...html.matchAll(/byd_cloud\.simple\.(\w+)/g)].map(m => m[1]));
    const built = /^(title|sub)_(ok|out|saved)$|^(again|off|forget)_(title|body)$|^err_(signin|pin_rejected|no_car|no_answer)$|^second_hint_phone$/;
    assert.deepStrictEqual(Object.keys(T).filter(k => !used.has(k) && !built.test(k) && !simpleJs.includes("'" + k + "'")), []);
    console.log('Simple BYD Cloud page: all checks passed');
})().catch(e => { console.error(e); process.exit(1); });
