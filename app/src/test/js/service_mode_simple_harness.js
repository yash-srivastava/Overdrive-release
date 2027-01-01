'use strict';

// Run with: node app/src/test/js/service_mode_simple_harness.js
// The Simple Service Mode page, on the real scripts: nothing is started or claimed before the car has answered, a
// start sends what the question said and keeps the owner's saved picks, and a visit shows what the car reports.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const web = p => fs.readFileSync(path.join(__dirname, '../../main/assets/web', p), 'utf8');
const html = web('local/service-mode.html'), simpleJs = web('shared/service-mode-simple.js');
const src = web('shared/service-mode.js') + '\n' + simpleJs;
const en = JSON.parse(web('i18n/en.json'));
const ALL = 'automations keymap proximity roadsense rear_view widgets seat_positions dashcam vehicle_assistance deterrence remote_communication voice_assistant navigation updates hotspot_autostart'.split(' ');
const but = (...left) => ALL.filter(f => !left.includes(f));

function el(tag) {
    const cls = new Set(), attr = {};
    const e = {
        tagName: String(tag || 'div').toUpperCase(), children: [], parentNode: null, hidden: false, checked: false, disabled: false, value: '', on: {}, _text: '', style: {}, builds: 0,
        get className() { return [...cls].join(' '); }, set className(v) { cls.clear(); String(v).split(/\s+/).filter(Boolean).forEach(c => cls.add(c)); },
        get textContent() { return e._text + e.children.map(c => c.textContent).join(''); },
        set textContent(v) { e._text = String(v); e.children = []; e.builds++; },
        set innerHTML(v) { e._html = v; e.children = []; },
        classList: { add: c => cls.add(c), remove: c => cls.delete(c), contains: c => cls.has(c), toggle(c, v) { if (v) cls.add(c); else cls.delete(c); } },
        appendChild(c) { if (c.parentNode) c.parentNode.children = c.parentNode.children.filter(x => x !== c); c.parentNode = e; e.children.push(c); return c; },
        insertBefore(c) { return e.appendChild(c); },
        setAttribute(k, v) { attr[k] = String(v); }, getAttribute: k => (k in attr ? attr[k] : null),
        addEventListener(n, f) { (e.on[n] = e.on[n] || []).push(f); },
        fire(n) { (e.on[n] || []).forEach(f => f({ target: e })); },
        flip(v) { e.checked = v; e.fire('change'); },
        all: t => e.children.reduce((l, c) => l.concat(c.tagName === t ? [c] : [], c.all(t)), []),
        querySelectorAll: s => (s === 'input' ? e.all('INPUT') : s === 'input[data-package]:checked' ? e.all('INPUT').filter(i => i.checked) : []),
        querySelector: s => e.children.find(c => c.className.split(' ').includes(s.slice(1))) || null,
        focus() { if (!e.disabled) e.focused = true; },
        getBoundingClientRect: () => ({ top: 0, bottom: 0 })
    };
    return e;
}

const TODAY = '2026-12-28';
const OFF = { success: true, enabled: false, active: false, restoring: false, hidden: false, keep: {}, hiddenPackages: [], disabledFeatures: [], lastError: '', serverLocalDate: TODAY, timeZoneId: 'UTC' };
const visit = o => Object.assign({}, OFF, { enabled: true, active: true, hidden: true, entryHidden: true, alertsKept: true, keep: { dashcam: true }, disabledFeatures: but('dashcam'),
    home: { state: 'handed', stockHome: true }, cluster: 'stock', endsAtEpochMs: Date.UTC(2026, 11, 29, 23, 59, 59) }, o);
const preset = o => Object.assign({ hidden: false, keep: { dashcam: true, cabin_audio: false, alerts: true }, hiddenPackages: [], disabledFeatures: [], days: 7, exitKeys: [87, 87, 87, 88, 88, 88] }, o);
const APPS = [{ package: 'com.example.music', label: 'Music' }, { package: 'com.example.video', label: 'Video' }];
const wait = ms => new Promise(r => setTimeout(r, ms || 5));

/** The page against a car whose answers are car.*: an object, 'fail' (HTTP 500), 'offline', or a promise of one. */
async function open(car, o) {
    o = o || {};
    const els = {}, docOn = {}, winOn = {};
    car = Object.assign({ status: OFF, preset: preset(), apps: APPS, start: visit(), end: OFF }, car);
    const env = { car, ui: 'ui' in o ? o.ui : 'simple', answer: true, asked: [], toasts: [], calls: [] };
    const $ = env.$ = id => (els[id] = els[id] || el(/^(svDay_|sv(Dashcam|Alerts|Sound|Leave)$|smPause|smKeep|smHideOver)/.test(id) ? 'input' : 'div'));
    for (const m of html.matchAll(/id="(s[mv][A-Za-z_]+)"([^>]*)>/g)) { $(m[1]).hidden = / hidden/.test(m[2]); $(m[1]).disabled = / disabled/.test(m[2]); $(m[1]).checked = / checked/.test(m[2]); }
    ['smRestoreError', 'smRecoveryHint'].forEach(id => { const n = el('div'); n.className = 'info-note'; $(id).appendChild(n); });
    el('div').appendChild($('smStillVisible')); $('smStillVisible').parentNode.appendChild($('smComboEditor'));
    const look = k => k.split('.').reduce((n, p) => (n == null ? n : n[p]), en);
    const put = (v, vars) => Object.keys(vars || {}).reduce((s, k) => s.split('{' + k + '}').join(vars[k]), v);
    const window = {
        innerHeight: 844, scrollBy: (x, y) => { env.jumped = y; }, getComputedStyle: () => ({}),
        setTimeout: (f, ms) => setTimeout(f, Math.min(ms, 20)), clearTimeout, setInterval: f => { env.tick = f; return 1; }, clearInterval: () => { env.tick = null; },
        addEventListener: (n, f) => { winOn[n] = f; },
        BYD: {
            i18n: { t: (k, v) => { const s = look(k); return s == null ? k : put(s.other || s, v); }, plural: (k, n) => put(look(k)[n === 1 ? 'one' : 'other'], { count: n }), onChange() {} },
            core: { toast: t => env.toasts.push(t) },
            utils: { confirmDialog: async q => { env.asked.push(q); if (env.during) env.during(); return env.answer; } }
        }
    };
    const document = {
        hidden: false, querySelector: () => o.nav || null, getElementById: id => (id === 'odAdvHere' || id === 'svAdvHint' ? null : $(id)), createElement: el, addEventListener: (n, f) => { (docOn[n] = docOn[n] || []).push(f); },
        createTextNode: t => { const n = el('#text'); n.textContent = t; return n; },
        documentElement: { lang: 'en', getAttribute: n => (n === 'data-od-ui' ? env.ui : n === 'data-android-embed' && o.embed ? '1' : null) }
    };
    const fetch = async (url, options) => {
        const post = options.method === 'POST', name = url.split('/').pop(), key = post && name === 'preset' ? 'save' : name;
        const kept = key === 'save' && !car.save;
        if (kept) Object.assign(car.preset, JSON.parse(options.body));
        env.calls.push(post ? { post: name, body: JSON.parse(options.body) } : { get: name });
        const a = kept ? { success: true, preset: car.preset } : await (typeof car[key] === 'function' ? car[key]() : car[key]);
        if (a === 'offline') throw new TypeError('Failed to fetch');
        const body = a === 'fail' ? { success: false, error: 'Not ready' } : a && a.error ? a
            : key === 'preset' ? { success: true, preset: a, ownerPin: o.pin } : key === 'apps' ? { success: true, apps: a } : a || { success: true };
        return { ok: a !== 'fail' && !(a && a.error), status: a === 'fail' ? 500 : 200, json: async () => JSON.parse(JSON.stringify(body)) };
    };
    vm.runInContext(src, vm.createContext({ window, document, fetch, BYD: window.BYD, console, setTimeout, clearTimeout, Error, TypeError }));
    docOn.DOMContentLoaded.forEach(f => f());
    await wait();
    env.page = window.ServiceMode;
    env.mode = async ui => { env.ui = ui; winOn['od:ui-mode'](); await wait(); };
    env.shown = async () => { docOn.visibilitychange.forEach(f => f()); await wait(); };
    env.tap = async id => { if (!$(id).disabled) $(id).fire('click'); await wait(); };
    env.posts = n => env.calls.filter(c => c.post && (!n || c.post === n));
    env.gets = n => env.calls.filter(c => c.get === n).length;
    env.text = id => $(id).textContent;
    return env;
}

(async () => {
    // Nothing before the car has answered, and nothing when it does not.
    let p = await open({ status: new Promise(() => {}), preset: new Promise(() => {}) });
    assert.deepStrictEqual(['svWait', 'svFail', 'svMain', 'svOptions', 'svVisit'].map(i => p.$(i).hidden), [false, true, true, true, true]);
    p.$('svStart').fire('click'); await wait();
    assert.strictEqual(p.posts().length + p.asked.length, 0, 'a tap before the answers starts nothing');
    for (const car of [{ status: 'fail' }, { status: 'offline' }, { preset: 'fail' }, { preset: 'offline' }]) {
        p = await open(car);
        assert.ok(!p.$('svFail').hidden && p.$('svMain').hidden && p.$('svOptions').hidden, 'a failed read says so: ' + JSON.stringify(car));
        p.$('svStart').fire('click'); await wait();
        assert.strictEqual(p.posts().length, 0);
        Object.assign(p.car, { status: OFF, preset: preset() });
        await p.tap('svRetry');
        assert.ok(p.$('svFail').hidden && !p.$('svMain').hidden && !p.$('svStart').disabled, 'Retry reads both again');
    }
    // The apps hidden last time: a start without the list would forget them.
    p = await open({ apps: 'fail', preset: preset({ hidden: true, hiddenPackages: ['com.example.video'] }) });
    assert.ok(p.$('svStart').disabled && !p.$('svAppsFail').hidden);
    p.car.apps = APPS; await p.tap('svAppsFailBtn');
    assert.ok(!p.$('svStart').disabled && p.$('svAppsFail').hidden);
    await p.tap('svStart');
    assert.deepStrictEqual(p.posts('start')[0].body.hiddenPackages, ['com.example.video']);
    p = await open({ apps: 'fail' });
    assert.ok(!p.$('svStart').disabled, 'no app was saved: the list is not needed');
    assert.ok(!p.$('svAppsRetry').hidden && /Could not load/.test(p.text('svAppsNote')));

    // Hide OverDrive, one tap and one question; the owner's own picks are sent back so that they stay saved.
    p = await open({ preset: preset({ hidden: true, disabledFeatures: ['updates', 'proximity'] }) }, { embed: true, pin: true });
    assert.strictEqual(p.text('svStart'), 'Hide OverDrive');
    assert.strictEqual(p.text('svBack'), 'OverDrive comes back by itself at the end of Tuesday, Dec 29.');
    assert.strictEqual(p.text('svSummary'), 'Dashcam kept · Messages to your phone · No app hidden');
    p.answer = false; await p.tap('svStart');
    assert.ok(!p.posts().length && p.$('svStart').focused, 'Cancel sends nothing, and the keyboard stays on the button');
    for (const re of [/^This screen closes right away/, /end of Tuesday, Dec 29\./, /If you use Proximity, the car no longer locks or unlocks/, /Next track ×3, Previous track ×3/]) assert.ok(re.test(p.asked[0].body), p.asked[0].body);
    p.answer = true; p.$('svDay_tomorrow').checked = false; p.$('svDay_week').flip(true); await p.tap('svStart');
    assert.deepStrictEqual(p.posts(), [{ post: 'start', body: { endDate: '2027-01-04', hiddenPackages: [], disabledFeatures: ['proximity', 'updates'], hidden: true, keep: { dashcam: true, cabin_audio: false, alerts: true } } }]);
    assert.ok(/Monday, Jan 4, 2027/.test(p.asked[1].body), 'another year is said: ' + p.asked[1].body);
    assert.ok(!p.$('svVisit').hidden && p.$('svMain').hidden, 'the reply is the visit');
    p = await open({}); await p.tap('svStart');
    assert.ok(!/This screen closes/.test(p.asked[0].body), 'a phone does not lose its page');
    assert.strictEqual(p.posts('start')[0].body.hidden, true, 'a first visit hides OverDrive');

    // The car is read again at the tap: another day, a visit already on, no answer.
    p = await open({}); p.car.status = Object.assign({}, OFF, { serverLocalDate: '2026-12-29' }); await p.tap('svStart');
    assert.ok(/Wednesday, Dec 30/.test(p.asked[0].body)); assert.strictEqual(p.posts('start')[0].body.endDate, '2026-12-30');
    p = await open({}); p.car.status = visit(); await p.tap('svStart');
    assert.ok(!p.asked.length && !p.posts().length && !p.$('svVisit').hidden, 'a visit began meanwhile');
    p = await open({}); p.car.status = 'fail'; await p.tap('svStart'); assert.strictEqual(p.toasts[0], 'Not ready', 'it answered: its own reason');
    p = await open({}); p.car.status = 'offline'; await p.tap('svStart');
    assert.ok(!p.asked.length && !p.posts().length && p.toasts[0] === "Can't reach the car.");
    assert.ok(!p.$('svStart').disabled, 'and it can be tried again');

    // A date to pick: only one the car takes.
    p = await open({}); p.$('svDay_tomorrow').checked = false; p.$('svDay_pick').flip(true);
    assert.ok(!p.$('svDateRow').hidden && p.$('svDate').value === '2026-12-29' && !p.$('svStart').disabled);
    for (const bad of ['', '2026-12-27', '2028-01-01']) { p.$('svDate').value = bad; p.$('svDate').fire('input'); assert.ok(p.$('svStart').disabled, bad); }

    // Only pause: everything but a kept dashcam, or the owner's own picks.
    p = await open({}); p.$('svLeave').flip(true);
    assert.strictEqual(p.text('svStart'), 'Pause OverDrive');
    assert.ok(p.$('svAlertsRow').hidden && p.$('svSoundRow').hidden && p.$('svKeysRow').hidden, 'a hidden visit has these, a pause does not');
    await p.tap('svStart');
    assert.deepStrictEqual([p.posts('start')[0].body.hidden, p.posts('start')[0].body.disabledFeatures], [false, but('dashcam')]);
    assert.ok(/no longer locks/.test(p.asked[0].body) && !/steering wheel/.test(p.asked[0].body));
    p = await open({ preset: preset({ disabledFeatures: ['updates'] }) });
    assert.ok(p.$('svLeave').checked && /Only what you picked/.test(p.text('svWhat')), 'the last visit only paused');
    assert.ok(/Sentry keeps watching/.test(p.text('svSentryText')), 'Deterrence goes on');
    p.$('svDashcam').flip(false); await wait(30); await p.tap('svStart');
    assert.deepStrictEqual(p.posts('start')[0].body.disabledFeatures, ['dashcam', 'updates']);
    assert.ok(!/locks/.test(p.asked[0].body), 'Proximity goes on: ' + p.asked[0].body);
    // An app ticked for a first visit does not turn Hide into Pause.
    p = await open({}); p.$('svAppsList').all('INPUT')[0].flip(true);
    assert.ok(p.text('svStart') === 'Hide OverDrive' && p.text('svAppsValue') === '1 app');

    // The dashcam was the only pick, and is kept after all: nothing is left to pause, not everything.
    p = await open({ preset: preset({ disabledFeatures: ['dashcam'] }) }); p.$('svDashcam').flip(true); await wait();
    assert.ok(p.$('svStart').disabled && /Nothing is picked/.test(p.text('svWhat')) && p.$('svDashcam').checked);
    assert.strictEqual(p.text('svStart'), 'Pause OverDrive');
    p.$('svAppsList').all('INPUT')[0].flip(true); assert.ok(p.text('svStart') === 'Hide my apps' && /^Your apps come back/.test(p.text('svBack')));
    await p.tap('svStart'); assert.deepStrictEqual(p.posts('start')[0].body.disabledFeatures, []);
    assert.ok(p.asked[0].title === 'Hide your apps now?' && p.asked[0].confirmLabel === 'Hide my apps' && /^Your apps come back/.test(p.asked[0].body), 'only apps: nothing of OverDrive is said to pause');
    // A full pause, saved by its start, is still one the next time.
    p = await open({ preset: preset({ disabledFeatures: but('dashcam') }) }); assert.ok(/most of its other features pause/.test(p.text('svWhat')));
    // A hidden visit's dashcam switch leaves what a pause stops as it was.
    p = await open({ preset: preset({ hidden: true, disabledFeatures: ['updates'] }) }); p.$('svDashcam').flip(false); await wait();
    assert.deepStrictEqual(p.posts('preset')[0].body, { keep: { dashcam: false, cabin_audio: false, alerts: true } });
    p.$('svLeave').flip(true);
    assert.ok(p.$('svDashcam').checked && /Dashcam kept/.test(p.text('svSummary')));

    // Only apps hidden last time: nothing of OverDrive pauses, now or for Telegram.
    p = await open({ preset: preset({ hiddenPackages: ['com.example.video'] }) });
    assert.ok(p.text('svStart') === 'Hide my apps' && p.$('svLeave').checked && /Nothing is picked/.test(p.text('svWhat')));
    await p.tap('svStart');
    let body = p.posts('start')[0].body;
    assert.deepStrictEqual([body.hidden, body.hiddenPackages, body.disabledFeatures], [false, ['com.example.video'], []]);
    p = await open({ preset: preset({ hiddenPackages: ['com.example.video'] }) }); p.$('svDashcam').flip(false); await wait();
    assert.deepStrictEqual(p.posts('preset')[0].body.disabledFeatures, ['dashcam'], 'stopping the dashcam is then a pick');

    // "Leave OverDrive on the screen" is saved as it changes, and Advanced shows what is saved.
    p = await open({ preset: preset({ hidden: true }) }); p.$('svLeave').flip(true); await wait();
    assert.deepStrictEqual(p.posts().map(c => c.body), [{ hidden: false, disabledFeatures: but('dashcam') }]);
    let q = await open({ preset: p.car.preset }); assert.ok(q.$('svLeave').checked && q.text('svStart') === 'Pause OverDrive', 'still on after a reload');
    await p.mode('advanced'); assert.ok(!p.$('smHideOverDrive').checked && p.car.preset.hidden === false);
    for (const [saved, was] of [[{ hidden: true }, false], [{}, false], [{ disabledFeatures: ['updates'] }, true]]) {
        p = await open({ save: 'fail', preset: preset(saved) }); p.$('svLeave').flip(!was); await wait();
        assert.ok(p.$('svLeave').checked === was && p.$('smHideOverDrive').checked === !!saved.hidden && p.toasts[0] === 'Not ready', JSON.stringify(saved));
    }

    // Nothing about a start is said before the saved choices are read.
    let read; p = await open({ preset: new Promise(r => { read = r; }) });
    assert.deepStrictEqual(['svWait', 'svMain', 'svSentry', 'svOptions'].map(i => p.$(i).hidden), [false, true, true, true]);
    read(preset({ disabledFeatures: ['updates'] })); await wait();
    assert.ok(p.$('svWait').hidden && !p.$('svMain').hidden && p.text('svStart') === 'Pause OverDrive');

    // The key combo being saved: a start, or a return to the page, waits for it and keeps what was ticked.
    let saveKeys; p = await open({ preset: preset({ hidden: true, exitKeys: [88, 88, 88] }), save: () => new Promise(r => { saveKeys = () => r({ success: true, preset: p.car.preset }); }) });
    p.$('svAppsList').all('INPUT')[0].flip(true);
    for (const id of ['svKeysChange', 'smComboDefault', 'smComboSave']) await p.tap(id);
    p.car.preset.exitKeys = [87, 87, 87, 88, 88, 88];
    await p.shown(); await p.tap('svStart');
    assert.ok(!p.asked.length && p.text('svAppsValue') === '1 app', 'waiting');
    saveKeys(); await wait();
    assert.ok(p.asked.length === 1 && /Next track ×3/.test(p.asked[0].body) && !p.toasts.some(t => /Something changed/.test(t)), String(p.toasts));
    assert.deepStrictEqual(p.posts('start')[0].body.hiddenPackages, ['com.example.music']);

    // Live regions are written when their words change, not at every draw; the focus follows the card.
    p = await open({}); await p.tap('svStart');
    assert.ok(p.$('svVisitTitle').focused, 'after a start');
    const builds = ids => ids.map(i => p.$(i).builds);
    let said = builds(['svVisitTitle', 'svVisitSub']); p.car.status = visit(); p.tick(); await wait(); p.tick(); await wait();
    assert.deepStrictEqual(builds(['svVisitTitle', 'svVisitSub']), said);
    p.car.end = () => { p.car.status = OFF; return OFF; }; await p.tap('svEnd'); await wait();
    assert.ok(p.$('svStart').focused, 'after the end, once the choices are read again');
    p = await open({ apps: 'fail', preset: preset({ hidden: true, hiddenPackages: ['com.example.video'] }) });
    said = builds(['svAppsNote', 'svAppsFailText']); await p.tap('svOptionsBtn');
    assert.deepStrictEqual(builds(['svAppsNote', 'svAppsFailText']), said);

    // The ADB rescue of classic: in Details during the visit, on the card while restoring.
    const rescue = { hiddenPackages: ['a.b'], rescueScriptPath: '/x/rescue.sh' };
    p = await open({ status: visit(rescue) });
    assert.ok(!p.$('svRescue').hidden && p.$('svRescue').parentNode === p.$('svDetailsBody') && /can't end the visit itself.* sh \/x\/rescue\.sh\./.test(p.text('svRescue')), p.text('svRescue'));
    p = await open({ status: visit(Object.assign({ active: false, restoring: true, lastError: 'a.b: still off' }, rescue)) });
    assert.ok(!p.$('svRescue').hidden && p.$('svRescue').parentNode === p.$('svVisit') && /sh \/x\/rescue\.sh/.test(p.text('svRescue')));
    p = await open({ status: visit({ hidden: false, disabledFeatures: ['updates'] }) });
    assert.ok(p.$('svRescue').hidden, 'nothing an uninstall would leave behind');

    // The year is the car's: west of UTC, Dec 31 ends in January there.
    p = await open({ status: visit({ timeZoneId: 'America/Los_Angeles', endsAtEpochMs: Date.UTC(2027, 0, 1, 7, 59, 59) }) });
    assert.strictEqual(p.text('svVisitSub'), 'Until the end of Thursday, Dec 31');

    // A choice is saved as it changes, nothing else with it; not saved, the switch goes back and says so.
    p = await open({}); p.$('svSound').flip(true); await wait();
    assert.deepStrictEqual(p.posts('preset').map(c => c.body), [{ keep: { dashcam: true, cabin_audio: true, alerts: true } }]);
    await p.tap('svStart'); assert.ok(p.posts('start').length === 1 && !p.toasts.length, 'its own save is not a change made elsewhere');
    await p.mode('advanced'); p.$('smKeepDashcam').flip(false); await wait(40);
    assert.strictEqual(p.posts('preset')[1].body.hidden, true, 'a later save does not undo what the start saved');
    // After a hidden visit with one app and no picks, Leave shows what the car now holds: that app, nothing paused.
    p = await open({ preset: preset({ hidden: true, hiddenPackages: ['com.example.video'] }) }); p.$('svLeave').flip(true); await wait();
    assert.ok(p.text('svStart') === 'Pause OverDrive' && /most of its other features/.test(p.text('svWhat')));
    // Saved apps all gone: the same default whichever interface opened first.
    // Only apps: the switch off and on again is back where it was, and the button does not change name while the list loads.
    p = await open({ preset: preset({ hiddenPackages: ['com.example.video'] }) }); assert.strictEqual(p.text('svStart'), 'Hide my apps');
    p.$('svLeave').flip(false); await wait(); p.$('svLeave').flip(true); await wait();
    assert.strictEqual(p.text('svStart'), 'Hide my apps'); assert.deepStrictEqual(p.car.preset.disabledFeatures, []);
    p = await open({ preset: preset({ hiddenPackages: ['com.example.video'] }), apps: 'fail' }); assert.ok(p.text('svStart') === 'Hide my apps' && p.$('svStart').disabled);
    for (const ui of ['simple', 'advanced']) { p = await open({ preset: preset({ hiddenPackages: ['com.example.gone'] }) }, { ui }); if (ui !== 'simple') await p.mode('simple'); assert.ok(p.$('svLeave').checked, ui); }
    // Start while a keep switch's save fails: nothing is asked or sent.
    for (const id of ['svSound', 'svDashcam']) {
        let no; p = await open({ save: () => new Promise(r => { no = () => r('fail'); }), preset: preset({ hidden: true }) });
        p.$(id).flip(!p.$(id).checked); const tapped = p.tap('svStart'); await wait(); no(); await tapped; await wait(); assert.ok(!p.asked.length && !p.posts('start').length, id);
    }
    // Start during that save, which then fails: the other kind of visit is not offered instead.
    let fail; p = await open({ save: () => new Promise(r => { fail = () => r('fail'); }), preset: preset({ hidden: true }) }); p.$('svLeave').flip(true); const going = p.tap('svStart');
    await wait(); fail(); await going; await wait(); assert.ok(!p.asked.length && p.toasts[0] === 'Not ready' && p.text('svStart') === 'Hide OverDrive');
    // The saved picks and the saved switch differ: a failed save goes back to the picks.
    for (const [picks, kept] of [[['updates'], true], [['updates', 'dashcam'], false]]) {
        p = await open({ save: 'fail', preset: preset({ disabledFeatures: picks, keep: { dashcam: !kept, cabin_audio: false, alerts: true } }) });
        assert.strictEqual(p.$('svDashcam').checked, kept); p.$('svDashcam').flip(!kept); await wait(); assert.strictEqual(p.$('svDashcam').checked, kept);
    }
    // The last pick taken off, then put back: saved both times.
    p = await open({ preset: preset({ disabledFeatures: ['dashcam'] }) }); p.$('svDashcam').flip(true); await wait(); p.$('svDashcam').flip(false); await wait();
    assert.deepStrictEqual(p.posts('preset').map(c => c.body.disabledFeatures), [[], ['dashcam']]);
    for (const [bad, said] of [['offline', "Can't reach the car."], ['fail', 'Not ready']]) {
        p = await open({ save: bad, preset: preset({ disabledFeatures: ['updates'] }) }); p.$('svDashcam').flip(false); await wait();
        assert.ok(p.$('svDashcam').checked && !p.page.ownFeatures.has('dashcam') && p.toasts[0] === said, String(p.toasts));
    }
    p = await open({}); p.$('svDashcam').flip(false); await wait(); assert.deepStrictEqual(p.posts('preset')[0].body, { keep: { dashcam: false, cabin_audio: false, alerts: true } }, 'no picks: none is made up');
    // Two taps the car never took: the switch shows what the car has.
    for (const [id, was] of [['svDashcam', true], ['svAlerts', true], ['svSound', false]]) for (const picks of [[], ['updates']]) {
        const no = []; p = await open({ save: () => new Promise(r => no.push(() => r('fail'))), preset: preset({ disabledFeatures: picks }) });
        p.$(id).flip(!was); p.$(id).flip(was); await wait(); no[0](); await wait(); assert.strictEqual(p.$(id).checked, was, id); no[1](); await wait();
        assert.ok(p.$(id).checked === was && p.page.ownFeatures.has('dashcam') === false, id);
    }
    // With the owner's own picks, the dashcam's choice is one of them: it holds on the next visit to the page.
    p = await open({ preset: preset({ disabledFeatures: ['updates'] }) }); p.$('svDashcam').flip(false); await wait();
    assert.deepStrictEqual(p.posts('preset')[0].body.disabledFeatures, ['updates', 'dashcam']);
    p = await open({ preset: p.car.preset }); assert.ok(!p.$('svDashcam').checked && p.$('svLeave').checked);
    p.$('svDashcam').flip(true); await wait(); assert.deepStrictEqual(p.posts('preset')[0].body.disabledFeatures, ['updates']);
    p.$('svSound').flip(true); await wait(); assert.ok(!('disabledFeatures' in p.posts('preset')[1].body));
    p = await open({ preset: preset({ hidden: true, exitKeys: [88, 88, 88] }) }); for (const id of ['svKeysChange', 'smComboDefault', 'smComboSave', 'svStart']) await p.tap(id);
    assert.ok(p.posts('start').length === 1 && /Next track ×3, Previous track ×3/.test(p.asked[0].body), 'nor are the keys saved here');
    // The start waits for a save under way.
    let done; p = await open({ save: () => new Promise(r => { done = () => r({ success: true, preset: p.car.preset }); }) }); p.$('svAlerts').flip(false); await p.tap('svStart');
    assert.ok(!p.asked.length); p.car.preset.keep.alerts = false; done(); await wait(); assert.strictEqual(p.posts('start')[0].body.keep.alerts, false);

    // Changed on another device while the page was open: read again, asked again, nothing older written over it.
    const other = preset({ hidden: true, hiddenPackages: ['com.example.video'], keep: { dashcam: true, cabin_audio: false, alerts: false }, exitKeys: [88, 88, 88] });
    p = await open({ preset: preset({ hidden: true, hiddenPackages: ['com.example.music'] }) }); p.car.preset = other; await p.tap('svStart');
    assert.ok(!p.asked.length && !p.posts().length && /Something changed/.test(p.toasts[0]));
    await p.tap('svStart');
    assert.ok(/: Previous track ×3\./.test(p.asked[0].body)); assert.deepStrictEqual(p.posts('start')[0].body.hiddenPackages, ['com.example.video']);
    p = await open({}); p.car.preset = other; await p.shown(); assert.ok(p.text('svAppsValue') === '1 app' && !p.$('svAlerts').checked);
    p = await open({}); p.$('svAppsList').all('INPUT')[0].flip(true); await p.shown(); assert.strictEqual(p.text('svAppsValue'), '1 app', 'unsaved picks stay when nothing changed');
    // A save made here does not hide them either, from any of the three places that save.
    for (const act of [async () => p.$('svSound').flip(true), async () => { for (const id of ['svKeysChange', 'smComboDefault', 'smComboSave']) await p.tap(id); }, async () => { await p.mode('advanced'); p.$('smKeepDashcam').flip(false); await wait(40); await p.mode('simple'); }]) {
        p = await open({ preset: preset({ hidden: true, hiddenPackages: ['com.example.music'] }) }); p.car.preset = preset({ hidden: true, hiddenPackages: ['com.example.video'] }); await act(); await wait(); await p.tap('svStart');
        assert.ok(!p.asked.length && !p.posts('start').length && /Something changed/.test(p.toasts[p.toasts.length - 1]), String(act));
    }
    // ... or while the question was open.
    p = await open({}); p.during = () => { p.car.preset = other; }; await p.tap('svStart'); assert.ok(p.asked.length === 1 && !p.posts().length && /Something changed/.test(p.toasts[0]));
    p = await open({}); p.during = () => { p.car.status = visit(); }; await p.tap('svStart'); assert.ok(!p.posts().length && !p.$('svVisit').hidden);
    p = await open({}); p.during = () => { p.car.status = Object.assign({}, OFF, { serverLocalDate: '2026-12-29' }); }; await p.tap('svStart'); assert.ok(!p.posts().length, 'midnight went by');
    p = await open({ status: visit({ hidden: false, disabledFeatures: ['updates'] }) }); p.during = () => { p.car.status = visit(); }; await p.tap('svEnd');
    assert.ok(p.asked.length === 1 && !p.posts().length && /Something changed/.test(p.toasts[0]), 'another visit than the one asked about');

    // The apps a visit hid are read again after it, whichever interface saw the visit.
    for (const ui of ['simple', 'advanced']) {
        p = await open({ status: visit({ hiddenPackages: ['com.example.video'] }), apps: [APPS[0]], preset: preset({ hidden: true, hiddenPackages: ['com.example.video'] }) }, { ui });
        p.car.status = OFF; p.car.apps = APPS; p.tick(); await wait(); if (ui !== 'simple') await p.mode('simple'); await p.tap('svStart');
        assert.deepStrictEqual(p.posts('start')[0].body.hiddenPackages, ['com.example.video'], ui);
    }
    // An empty list, with apps hidden last time: said, and nothing is called "None" while the list is awaited.
    p = await open({ apps: [], preset: preset({ hidden: true, hiddenPackages: ['com.example.video'] }) });
    assert.ok(!p.$('svAppsFail').hidden && !p.$('svStart').disabled && /stay visible/.test(p.text('svAppsFailText'))); p.car.apps = APPS; await p.tap('svAppsFailBtn');
    assert.ok(p.$('svAppsFail').hidden && p.text('svAppsValue') === '1 app');
    p = await open({ apps: 'fail', preset: preset({ hiddenPackages: ['com.example.video'] }) });
    assert.ok(!/app/.test(p.text('svSummary')) && p.text('svAppsValue') === '');

    // A refusal, or no answer, does not say that nothing happened.
    p = await open({ start: { success: false, error: 'Could not turn off com.example.video' } }); const no = p.car.start; p.car.start = () => { p.car.status = visit(); return no; }; await p.tap('svStart');
    assert.ok(p.toasts[0] === 'Could not turn off com.example.video' && !p.$('svVisit').hidden);
    p = await open({}); p.car.start = () => { p.car.status = 'offline'; return 'offline'; }; await p.tap('svStart');
    assert.ok(!p.$('svFail').hidden && p.$('svMain').hidden && p.$('svVisit').hidden, 'not known: neither on nor off');

    // A visit, as the car reports it.
    p = await open({ status: visit({ entryHidden: false }) });
    assert.ok(p.text('svVisitTitle') === 'Hiding OverDrive…' && /still on the car/.test(p.text('svVisitSub')));
    p.car.status = visit({ hiddenPackages: ['com.example.gone'], lastError: 'com.example.gone: still on' }); p.tick(); await wait();
    assert.strictEqual(p.text('svVisitTitle') + '/' + p.text('svVisitSub'), 'OverDrive is hidden/Until the end of Tuesday, Dec 29');
    for (const s of ['Dashcam kept', 'Messages to your phone are on', '1 app hidden', 'Sentry keeps recording', 'com.example.gone: still on']) assert.ok(p.text('svRows').includes(s), s);
    assert.ok(/BYD's home screen/.test(p.text('svFacts')) && /com\.example\.gone/.test(p.text('svFacts')));
    const built = ['svRows', 'svFacts', 'svVisitKeys', 'smActiveDetails'].map(i => p.$(i).builds);
    p.tick(); await wait(); p.tick(); await wait();
    assert.deepStrictEqual(['svRows', 'svFacts', 'svVisitKeys', 'smActiveDetails'].map(i => p.$(i).builds), built, 'the same answer rebuilds nothing');
    p = await open({ status: visit({ alertsKept: false, disabledFeatures: ALL }) });
    assert.ok(!/Messages/.test(p.text('svRows')) && /Dashcam paused/.test(p.text('svRows')));
    p = await open({ status: visit({ hidden: false, alertsKept: false, disabledFeatures: ['updates', 'dashcam'] }), preset: 'fail' });
    assert.ok(/OverDrive is paused/.test(p.text('svVisitTitle')) && /2 features paused/.test(p.text('svRows')) && /App updates/.test(p.text('svFacts')) && p.$('svVisitKeysBox').hidden);
    p = await open({ status: visit({ hidden: false, alertsKept: false, disabledFeatures: [], hiddenPackages: ['a.b'] }) }); await p.tap('svEnd');
    assert.ok(p.text('svVisitTitle') === 'Your apps are hidden' && !/paused|Dashcam/.test(p.text('svRows')) && p.asked[0].title === 'Show your apps now?' && p.asked[0].body === 'The apps you hid show again on the car.');
    for (const home of [{ state: 'kept', stockHome: false }, { state: 'handing', stockHome: false }]) assert.ok(/Home screen/.test((await open({ status: visit({ home }) })).text('svRows')), "OverDrive's home is still there");
    assert.ok(!/Home screen/.test((await open({ status: visit({ active: false, restoring: true, home: { state: 'none', stockHome: true } }) })).text('svRows')), 'no launcher, nothing to wait for');
    p = await open({ status: visit({ preset: 1 }), preset: 'fail' });
    assert.ok(p.$('svVisitKeysBox').hidden, 'keys that were not read are not shown');

    // The end: asked once, then the choices and the apps are read again.
    p = await open({ status: visit({ hiddenPackages: ['a.b'] }) }); p.answer = false; await p.tap('svEnd');
    assert.ok(/garage still has it/.test(p.asked[0].body) && /apps you hid show again/.test(p.asked[0].body) && /locks and unlocks by itself/.test(p.asked[0].body) && !p.posts().length);
    p.answer = true; const before = [p.gets('preset'), p.gets('apps')]; p.car.end = () => { p.car.status = OFF; return OFF; }; await p.tap('svEnd'); await wait();
    assert.deepStrictEqual(p.posts(), [{ post: 'end', body: { reason: 'phone' } }]);
    assert.ok(!p.$('svMain').hidden && !p.tick, 'off: no more polling');
    assert.deepStrictEqual([p.gets('preset'), p.gets('apps')], before.map(n => n + 1));
    p = await open({ status: visit({ hidden: false, disabledFeatures: ['updates'] }) }); await p.tap('svEnd');
    assert.ok(!/locks/.test(p.asked[0].body));
    p = await open({ status: visit({ active: false, restoring: true, home: { state: 'restoring', stockHome: true }, lastError: 'x: off' }) });
    assert.ok(p.$('svEnd').hidden && p.$('svDetails').hidden && /Icon not back yet/.test(p.text('svRows')) && /x: off/.test(p.text('svRows')));
    // Started or ended elsewhere while the page was in the background.
    p = await open({}); p.car.status = visit(); await p.shown(); assert.ok(!p.$('svVisit').hidden);

    // Each interface has its own page: the choices and the key editor follow.
    p = await open({}); await p.tap('svKeysChange');
    assert.ok(p.$('smComboEditor').parentNode === p.$('svEditor') && !p.$('smComboEditor').hidden);
    assert.ok(!p.jumped, 'the Start bar Simple does not show is not cleared');
    p.$('svAppsList').all('INPUT')[1].flip(true);
    assert.strictEqual(p.$('smApps').all('INPUT').length, 0, 'the classic list is not built behind Simple');
    await p.mode('advanced');
    assert.ok(p.$('smComboEditor').parentNode === p.$('smStillVisible').parentNode);
    assert.deepStrictEqual(p.$('smApps').all('INPUT').map(i => i.checked), [false, true]);
    assert.strictEqual(p.text('smStatusTitle'), 'Service Mode is off');
    p.$('smApps').all('INPUT')[1].flip(false); await p.mode('simple');
    assert.strictEqual(p.text('svAppsValue'), 'None', 'and back');
    p.page.editCombo(false); await p.tap('svKeysChange'); assert.ok(!p.jumped, 'nor after a visit to Advanced');
    // A phone's bottom nav does not cover the editor's Save; where it is not shown, nothing scrolls.
    for (const [height, by] of [[78, 58], [0, undefined]]) {
        p = await open({}, { nav: { offsetHeight: height, getBoundingClientRect: () => ({ top: height && 766 }) } }); await p.mode('advanced'); await p.mode('simple');
        p.$('smComboSave').getBoundingClientRect = () => ({ bottom: 800 }); await p.tap('svKeysChange'); assert.strictEqual(p.jumped, by);
    }
    // A look at Advanced is not a choice; a choice made on either side holds on the other.
    p = await open({}); p.$('svAppsList').all('INPUT')[0].flip(true); await p.mode('advanced'); assert.ok(!p.$('smHideOverDrive').checked); await p.mode('simple');
    assert.strictEqual(p.text('svStart'), 'Hide OverDrive');
    p = await open({ preset: preset({ hidden: true }) }); p.$('svLeave').flip(true); await p.mode('advanced');
    assert.ok(!p.$('smHideOverDrive').checked && !p.$('smPauseUpdates').disabled, 'one by one can be picked');
    p.$('smPauseUpdates').flip(false); await p.mode('simple');
    assert.ok(p.text('svStart') === 'Pause OverDrive' && /Only what you picked/.test(p.text('svWhat')));
    await p.mode('advanced'); p.$('smHideOverDrive').flip(true); await p.mode('simple'); assert.strictEqual(p.text('svStart'), 'Hide OverDrive');
    for (const ui of [null, 'advanced']) {
        p = await open({ status: visit({ hiddenPackages: ['a.b'] }) }, { ui });
        assert.ok(p.$('svVisit').hidden && p.text('svRows') === '' && /a\.b/.test(p.text('smActiveDetails')), 'nothing of Simple in ' + ui);
        const n = p.gets('status'); await p.shown(); assert.strictEqual(p.gets('status'), n);
    }

    // Texts: every key used exists, every key is used; the oldest car browser reads the script.
    const keys = en.service_mode.simple, used = new Set();
    for (const m of (html + simpleJs).matchAll(/service_mode\.simple\.([a-z_]+)/g)) used.add(m[1]);
    for (const m of simpleJs.matchAll(/\b(?:ts|count)\(((?:[^()]|\((?:[^()]|\([^()]*\))*\))*)\)/g)) for (const k of m[1].replace(/=== '[a-z]+'/g, '').matchAll(/'([a-z_]+)'/g)) used.add(k[1]);
    for (const k of used) assert.ok(k in keys, 'missing text ' + k);
    for (const k of Object.keys(keys)) assert.ok(used.has(k), 'unused text ' + k);
    assert.ok(!/\?\.[a-z(\[]|\?\?|\.replaceAll\(|\.flat\(|\.\.\.[a-z]/.test(simpleJs));
    assert.ok(['smHero', 'smActiveCard', 'smSetup', 'smStartBar'].every(id => new RegExp('id="' + id + '"[^>]* data-advanced>').test(html)), 'the classic cards are hidden in Simple');
    console.log('service_mode_simple_harness: OK');
})().catch(error => { console.error(error); process.exit(1); });
