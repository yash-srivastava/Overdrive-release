'use strict';

// Run with node app/src/test/js/remote_access_simple_harness.js.
// New interface, real Proximity script: no write before the first status, each tap sends only its own keys,
// a dialog guards what can lock or open the car, and the page shows only what the car confirmed.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const web = path.join(__dirname, '../../main/assets/web');
const source = fs.readFileSync(path.join(web, 'shared/remote-access.js'), 'utf8');
const html = fs.readFileSync(path.join(web, 'local/remote-access.html'), 'utf8');
const settle = async () => { for (let i = 0; i < 5; i++) await new Promise(resolve => setImmediate(resolve)); };
const A = 'AA:BB:CC:DD:EE:01', B = 'AA:BB:CC:DD:EE:02';
const phone = (address, enabled) => ({ address, name: 'Phone ' + address.slice(-1), enabled, nearThreshold: -40, awayThreshold: -60 });

function el() {
    const node = { checked: false, hidden: false, disabled: false, textContent: '', children: [], on: {}, style: {}, parts: {}, classes: {},
        addEventListener(type, fn) { this.on[type] = fn; },
        appendChild(child) { this.children.push(child); },
        removeChild(child) { this.children.splice(this.children.indexOf(child), 1); },
        // A row built with innerHTML: one stable node per selector.
        querySelector(selector) { return this.parts[selector] || (this.parts[selector] = el()); },
        querySelectorAll(selector) { return selector === 'input' ? this.children.map(child => child.querySelector('input')) : []; },
        closest(selector) { return this.row || (this.row = Object.assign(el(), { rowOf: this, selector })); },
        setAttribute() {}, removeAttribute() {}, getAttribute: () => null };
    node.classList = { toggle(name, on) { node.classes[name] = on; }, add(name) { node.classes[name] = true; }, remove(name) { node.classes[name] = false; },
        contains: name => !!node.classes[name] };
    let value = '';
    Object.defineProperty(node, 'value', { get: () => value, set: next => { value = String(next); } });
    Object.defineProperty(node, 'firstChild', { get: () => node.children[0] || null });
    return node;
}

function fixture() {
    const nodes = {}, requests = [], asked = [], polls = [];
    for (const [tag, name] of html.matchAll(/<(input|select|button)\b[^>]*\bid="[^"]+"[^>]*>/g)) {
        const node = nodes[tag.match(/\sid="([^"]+)"/)[1]] = el();
        node.tagName = name.toUpperCase();
        node.disabled = /\sdisabled\b/.test(tag.replace(/="[^"]*"/g, ''));
    }
    const get = id => nodes[id] || (nodes[id] = el());
    const f = { get, asked, answer: true, custom: [],
        posts: () => requests.filter(r => r.options.method === 'POST').map(r => JSON.parse(r.options.body)),
        state: () => get('raSimpleState').textContent,
        async respond(url, data) {
            const request = requests.filter(r => r.url === (url[0] === '/' ? url : '/api/remote-access/' + url) && !r.done).pop();
            request.done = true;
            request.resolve({ ok: true, status: 200, json: () => Promise.resolve(data) });
            await settle();
        },
        // A risky tap reads the car first: answer with what the car has by then.
        async tap(node, on, now) {
            if (typeof node === 'string') node = get(node);
            node.checked = on; node.on.change(); await settle();
            if (now) await f.respond('status', now);
        },
        async press(id, now) { get(id).on.click(); await settle(); if (now) await f.respond('status', now); },
        // The long poll: no answer (null) or a reply.
        async poll(data) {
            f.timers.splice(0).forEach(run => run());
            const request = polls.pop();
            if (!data) request.onerror();
            else if (data.success === false) { request.status = 503; request.responseText = JSON.stringify(data); request.onload(); }
            else { request.status = 200; request.responseText = JSON.stringify(data); request.onload(); }
            await settle();
        },
        timers: [],
        phone: i => get('raSimplePhones').children[i].querySelector('input') };
    const context = {
        document: { hidden: false, getElementById: get, createElement: el, addEventListener() {},
            documentElement: { getAttribute: name => name === 'data-od-ui' ? 'simple' : null } },
        addEventListener() {},
        setTimeout: run => f.timers.push(run), clearTimeout() {}, setInterval: () => 1, clearInterval() {},
        XMLHttpRequest: function () { this.open = this.abort = this.setRequestHeader = () => {}; this.send = () => polls.push(this); },
        BYD: { utils: { toast() {}, confirmDialog(options) { asked.push(options); return Promise.resolve(f.answer); } } },
        OverdriveAppShell: { setCustomized: (source, rows) => { f.custom = rows; } },
        fetch: (url, options) => new Promise(resolve => requests.push({ url, options, resolve }))
    };
    context.window = context;
    // The page's own clock can be moved.
    const RealDate = Date;
    let fixed = 0;
    f.clock = ms => { fixed = ms; };
    context.Date = class extends RealDate { constructor(...args) { super(...(args.length ? args : [fixed || RealDate.now()])); } static now() { return fixed || RealDate.now(); } };
    vm.runInNewContext(source, context);
    context.RemoteAccess.init();
    return f;
}

function status(extra, top) {
    const config = Object.assign({ enabled: true, dryRun: false, unlockEnabled: true, lockEnabled: true, keepBluetoothOn: true,
        advancedMode: false, cloudFallback: true, keyFobEnabled: false, phones: [phone(A, true)], deviceAddress: A }, extra);
    return Object.assign({ success: true, config, savedConfig: config, events: [], devices: [{ address: A }, { address: B }],
        capabilities: { bluetooth: true, keyFob: true, keyFobLock: true }, runtime: { collectorFresh: true } }, top);
}
async function loaded(extra, top) {
    const f = fixture();
    await f.respond('status', status(extra, top));
    return f;
}
const same = (actual, expected, message) => assert.deepStrictEqual(JSON.parse(JSON.stringify(actual)), expected, message);

async function beforeFirstStatus() {
    const f = fixture();
    assert.strictEqual(f.state(), 'Checking…');
    for (const id of ['raSimpleOn', 'raSimpleKey', 'raSimpleUnlock', 'raSimpleLock']) {
        assert.strictEqual(f.get(id).disabled, true, id + ' waits for the car');
    }
    await f.tap('raSimpleUnlock', false);
    assert.strictEqual(f.posts().length, 0, 'nothing is sent before the first status');
}

async function ownKeysOnly() {
    let f = await loaded();
    assert.strictEqual(f.state(), 'On. Unlocks and locks your parked car.');
    await f.tap('raSimpleUnlock', false);
    same(f.posts(), [{ unlockEnabled: false }]);
    assert.strictEqual(f.state(), 'Saving…');
    await f.respond('config', status({ unlockEnabled: false }));
    assert.strictEqual(f.state(), 'On. Locks only.');

    // With only the key, Lock stands for both engine settings.
    f = await loaded({ keyFobEnabled: true, phones: [], lockEnabled: false });
    await f.tap('raSimpleLock', true, status({ keyFobEnabled: true, phones: [], lockEnabled: false }));
    await f.respond('status', status({ keyFobEnabled: true, phones: [], lockEnabled: false }));
    same(f.posts(), [{ lockEnabled: true, keyFobLockEnabled: true }]);
}

// Cancel must send nothing, whichever tap can lock or open the car. After a yes the car is read again: with the same
// question one write goes out, and with another one (the last config of each row) none.
async function dialogs() {
    const people = /people or pets/, dies = /battery dies/, near = /may unlock now/, away = /can lock now/;
    const keyOnly = { keyFobEnabled: true, phones: [phone(A, false)], keyFobLockEnabled: false };
    for (const [name, config, act, expected, changed, never] of [
        ['lock', { lockEnabled: false }, (f, now) => f.tap('raSimpleLock', true, now), [people, dies, away], { dryRun: true }],
        ['key-only lock', Object.assign({}, keyOnly, { lockEnabled: false }), (f, now) => f.tap('raSimpleLock', true, now), [people], { dryRun: true }, dies],
        ['unlock', { unlockEnabled: false }, (f, now) => f.tap('raSimpleUnlock', true, now), [near]],
        ['main switch', { enabled: false }, (f, now) => f.tap('raSimpleOn', true, now), [people, dies, near], { unlockEnabled: false }],
        ['start for real', { dryRun: true }, (f, now) => f.press('raSimpleFixBtn', now), [people, dies, near], { unlockEnabled: false }],
        ['key', {}, (f, now) => f.tap('raSimpleKey', true, now), [near], { phones: [phone(A, false)] }],
        ['key off beside a phone', { keyFobEnabled: true }, (f, now) => f.tap('raSimpleKey', false, now), [people, away], { phones: [phone(A, false)] }],
        ['last phone off, it held the key back', { keyFobEnabled: true, keyFobLockEnabled: true, phonePriority: true },
            (f, now) => f.tap(f.phone(0), false, now), [people, away], { keyFobEnabled: false }, dies],
        ['last phone off', {}, (f, now) => f.tap(f.phone(0), false, now), [/also turns automatic/], { keyFobEnabled: true }],
        // Something else can unlock by now, and no question is left: the yes was for turning it all off.
        ['last phone off, lock off', { lockEnabled: false }, (f, now) => f.tap(f.phone(0), false, now), [/also turns automatic/], { keyFobEnabled: true }],
        ['last phone off, another came', { lockEnabled: false }, (f, now) => f.tap(f.phone(0), false, now), [/also turns automatic/], { phones: [phone(A, true), phone(B, true)] }],
        ['key off, last one', Object.assign({}, keyOnly, { lockEnabled: false }), (f, now) => f.tap('raSimpleKey', false, now), [/also turns automatic/], { phones: [phone(A, true)] }],
        // With proximity live, the parked radio is all that holds the phones back.
        ['keep Bluetooth on', { keepBluetoothOn: false }, (f, now) => f.press('raSimpleFixBtn', now), [people, dies, near, away], { unlockEnabled: false }],
        ['keep Bluetooth on, lock only', { keepBluetoothOn: false, unlockEnabled: false }, (f, now) => f.press('raSimpleFixBtn', now), [people, dies, away], { unlockEnabled: true }, near],
        // The first phone arms the lock by phone, even where the Lock switch showed off.
        ['first phone on', keyOnly, (f, now) => f.tap(f.phone(0), true, now), [people, dies, near, away], { unlockEnabled: false }],
        ['first phone on, no unlock', Object.assign({}, keyOnly, { unlockEnabled: false, keyFobLockEnabled: true }),
            (f, now) => f.tap(f.phone(0), true, now), [people, dies, away], { unlockEnabled: true }, near]
    ]) {
        let f = await loaded(config);
        f.answer = false;
        await act(f, status(config));
        assert.strictEqual(f.asked.length, 1, name + ' asks');
        for (const words of expected) assert.ok(words.test(f.asked[0].body), name + ': ' + f.asked[0].body);
        if (never) assert.ok(!never.test(f.asked[0].body), name + ': ' + f.asked[0].body);
        assert.strictEqual(f.posts().length, 0, name + ': Cancel sends nothing');

        for (const other of [null, changed]) {
            if (other === undefined) continue;
            f = await loaded(config);
            await act(f, status(config));
            assert.strictEqual(f.posts().length, 0, name + ': read again after the answer');
            await f.respond('status', status(Object.assign({}, config, other)));
            assert.strictEqual(f.asked.length, 1, name + ' asks once');
            assert.strictEqual(f.posts().length, other ? 0 : 1, name + (other ? ': changed meanwhile' : ': sent'));
            assert.strictEqual(f.get('raError').textContent, other ? 'The settings changed meanwhile, so nothing was sent. Please try again.' : '', name);
        }
    }
    const f = await loaded({ lockEnabled: false });
    f.answer = false;
    await f.tap('raSimpleLock', true, status({ lockEnabled: false }));
    assert.strictEqual(f.get('raSimpleLock').checked, false, 'Cancel puts the switch back');

    // Practice only by now: nothing left to ask, so the tap goes through.
    const g = await loaded({ unlockEnabled: false });
    await g.tap('raSimpleUnlock', true, status({ unlockEnabled: false }));
    await g.respond('status', status({ unlockEnabled: false, dryRun: true }));
    same(g.posts(), [{ unlockEnabled: true }]);
}

// No dialog while it cannot act yet, but the car is read first: it may have been turned on since.
async function keepBluetoothOn() {
    for (const extra of [{ enabled: false }, { dryRun: true }]) {
        const config = Object.assign({ keepBluetoothOn: false }, extra), f = await loaded(config);
        await f.press('raSimpleFixBtn', status(config));
        assert.strictEqual(f.asked.length, 0);
        same(f.posts(), [{ keepBluetoothOn: true }]);
    }
    let f = await loaded({ keepBluetoothOn: false, enabled: false });
    f.answer = false;
    await f.press('raSimpleFixBtn', status({ keepBluetoothOn: false }));
    assert.strictEqual(f.asked.length, 1, 'turned on elsewhere: asks');
    assert.strictEqual(f.posts().length, 0);

    f = await loaded({ keepBluetoothOn: false });
    await f.press('raSimpleFixBtn', status({ keepBluetoothOn: false }));
    await f.respond('status', status({ keepBluetoothOn: false }));
    same(f.posts(), [{ keepBluetoothOn: true }]);
}

// DiLink 5 stops with the car unless parked keep-alive is on. Turning it on arms the car: fresh read, warnings, one write.
async function keepAwake() {
    const off = { blockedBy: 'di5_keep_alive_off' }, sentry = '/api/surveillance/config';
    let f = await loaded({}, off);
    assert.strictEqual(f.get('raSimpleFixBtn').hidden, false);
    f.answer = false;
    await f.press('raSimpleFixBtn', status({}, off));
    for (const words of ['12V battery', 'Sentry', 'people or pets', 'battery dies']) assert.ok(f.asked[0].body.includes(words), words);
    assert.strictEqual(f.posts().length, 0, 'Cancel sends nothing');

    f.answer = true;
    await f.press('raSimpleFixBtn', status({}, off));
    assert.strictEqual(f.posts().length, 0, 'read again after the answer');
    await f.respond('status', status({}, off));
    same(f.posts(), [{ di5ParkedKeepAlive: true, applyCurrentAccState: true }]);
    await f.respond(sentry, { success: true });
    await f.respond('status', status());
    assert.strictEqual(f.state(), 'On. Unlocks and locks your parked car.');

    // Practice only: nothing to arm, but the battery is still said.
    f = await loaded({ dryRun: true }, off);
    f.answer = false;
    await f.press('raSimpleFixBtn', status({ dryRun: true }, off));
    assert.ok(/12V battery/.test(f.asked[0].body) && !/people or pets/.test(f.asked[0].body), f.asked[0].body);

    // Turned on from another screen meanwhile: nothing to ask.
    f = await loaded({}, off);
    await f.press('raSimpleFixBtn', status());
    assert.strictEqual(f.asked.length + f.posts().length, 0);

    // Changed while the question stood: the answer no longer counts. Lock turned on elsewhere, then keep-alive itself.
    for (const [now, words] of [[status({}, off), 'The settings changed meanwhile, so nothing was sent. Please try again.'], [status({ lockEnabled: false }), '']]) {
        f = await loaded({ lockEnabled: false }, off);
        await f.press('raSimpleFixBtn', status({ lockEnabled: false }, off));
        await f.respond('status', now);
        assert.strictEqual(f.asked.length, 1);
        assert.strictEqual(f.posts().length, 0);
        assert.strictEqual(f.get('raError').textContent, words);
    }

    // No answer to that second read: nothing is sent.
    f = await loaded({}, off);
    await f.press('raSimpleFixBtn', status({}, off));
    await f.respond('status', { success: false, error: 'link lost' });
    assert.strictEqual(f.posts().length, 0);

    // Refused, or accepted without effect: say so and keep the button.
    for (const [reply, words] of [[{ success: false, error: 'No room' }, 'No room'], [{ success: true }, 'Could not save. Try again.']]) {
        f = await loaded({}, off);
        await f.press('raSimpleFixBtn', status({}, off));
        await f.respond('status', status({}, off));
        await f.respond(sentry, reply);
        await f.respond('status', status({}, off));
        assert.strictEqual(f.get('raError').textContent, words);
        assert.strictEqual(f.get('raSimpleFixBtn').hidden || f.get('raSimpleFixBtn').disabled, false);
    }

    // Saved, but the car no longer answers: claim nothing.
    f = await loaded({}, off);
    await f.press('raSimpleFixBtn', status({}, off));
    await f.respond('status', status({}, off));
    await f.respond(sentry, { success: true });
    await f.respond('status', { success: false, error: 'link lost' });
    assert.strictEqual(f.state(), "Can't reach the car.");
}

// The shell looks for the row's name, so it needs the row and not its switch.
async function changedRowsAreTagged() {
    const f = await loaded({ cloudFallback: false, notifyPush: true });
    assert.deepStrictEqual(Array.from(f.custom, row => row.rowOf), [f.get('raCloudFallback'), f.get('raNotifyPush')]);
}

// A server that answers with a reason: say it instead of "Changes are paused."
async function offlineReason() {
    const f = await loaded({ keepBluetoothOn: false });
    await f.press('raSimpleFixBtn');
    await f.respond('status', { success: false, error: 'Proximity is starting' });
    await f.respond('status', { success: false, error: 'Proximity is starting' });
    assert.strictEqual(f.state(), "Can't reach the car.");
    assert.strictEqual(f.get('raSimpleFixText').textContent, 'Proximity is starting');
    assert.strictEqual(f.posts().length, 0);

    const g = await loaded();
    for (let i = 0; i < 2; i++) await g.poll({ success: false, error: 'Proximity is starting' });
    assert.strictEqual(g.get('raSimpleFixText').textContent, 'Proximity is starting');
    await g.poll(null);
    assert.strictEqual(g.get('raSimpleFixText').textContent, 'Changes are paused.', 'no old reason once the link is gone');
}

// Off in between: turning it on again gets the few seconds the car app needs, not an old fault.
async function graceStartsAgain() {
    const stale = { runtime: { collectorFresh: false } }, f = await loaded({}, stale);
    assert.strictEqual(f.state(), 'Checking…');
    await f.tap('raSimpleOn', false);
    await f.respond('config', status({ enabled: false }));
    f.clock(Date.now() + 3600000);
    await f.tap('raSimpleOn', true, status({ enabled: false }));
    await f.respond('status', status({ enabled: false }));
    await f.respond('config', status({}, stale));
    assert.strictEqual(f.state(), 'Checking…');
}

// The page does not poll while off: another screen may have turned it on since.
async function changedElsewhere() {
    const f = await loaded({ enabled: false, unlockEnabled: false });
    f.answer = false;
    await f.tap('raSimpleUnlock', true, status({ unlockEnabled: false }));
    assert.strictEqual(f.asked.length, 1, 'asks for what the car has now');
    assert.strictEqual(f.posts().length, 0);
}

async function backAfterAnOutage() {
    const f = await loaded();
    await f.poll(null);
    await f.poll(null);
    assert.strictEqual(f.state(), "Can't reach the car.");
    assert.strictEqual(f.get('raSimpleUnlock').disabled, true);
    await f.poll(status({ enabled: false }));
    assert.strictEqual(f.state(), 'Off.');
    assert.strictEqual(f.get('raSimpleUnlock').disabled, false);
}

// The phone list is replaced as a whole: it starts from the car's current one, not from what this page loaded.
async function phonesKeepTheirCalibration() {
    const f = await loaded();
    const fresh = status({ phones: [Object.assign(phone(A, true), { nearThreshold: -33 }), phone(B, false)] });
    await f.tap(f.phone(0), false, fresh);
    assert.strictEqual(f.posts().length, 0, 'read again after the dialog');
    await f.respond('status', fresh);
    same(f.posts(), [{ phones: [Object.assign(phone(A, false), { nearThreshold: -33 }), phone(B, false)], enabled: false }]);
}

async function refusedByTheCar() {
    let f = await loaded();
    await f.tap('raSimpleUnlock', false);
    await f.respond('config', status({ enabled: false, unlockEnabled: false }, { events: [{ type: 'error', message: 'Monitoring could not start' }] }));
    assert.strictEqual(f.state(), 'This switched off. Your car will not lock or unlock.');
    assert.strictEqual(f.get('raSimpleFixText').textContent, 'Monitoring could not start');
    assert.strictEqual(f.get('raSimpleOn').checked, false);

    f = await loaded();
    await f.tap('raSimpleUnlock', false);
    await f.respond('config', { success: false, error: 'link lost' });
    await f.respond('status', status());
    assert.strictEqual(f.get('raSimpleUnlock').checked, true, 'back to what the car has');
    assert.strictEqual(f.get('raError').textContent, 'link lost');
}

// A tap here must survive a later Save rules, and must not drop the edits waiting in the advanced form.
async function unsavedEditsAreKept() {
    const f = await loaded();
    f.get('raNotifyPush').checked = true;
    f.get('raNotifyPush').on.change();
    await f.tap('raSimpleUnlock', false);
    await f.respond('config', status({ unlockEnabled: false }));
    assert.strictEqual(f.get('raNotifyPush').checked, true, 'the unsaved edit is kept');
    f.get('raSettingsForm').on.submit({ preventDefault() {} });
    const sent = f.posts()[1];
    same([sent.unlockEnabled, sent.notifyPush, sent.phones.length], [false, true, 1]);

    // Applied, but the reply was lost: Save rules must not turn the lock on again.
    const g = await loaded();
    g.get('raNotifyPush').on.change();
    await g.tap('raSimpleLock', false);
    await g.respond('config', { success: false, error: 'link lost' });
    await g.respond('status', status({ lockEnabled: false }));
    g.get('raSettingsForm').on.submit({ preventDefault() {} });
    assert.strictEqual(g.posts()[1].lockEnabled, false);

    // No answer at all to "Start for real": the draft must not leave learning mode by itself.
    const h = await loaded({ dryRun: true });
    h.get('raNotifyPush').on.change();
    await h.press('raSimpleFixBtn', status({ dryRun: true }));
    await h.respond('status', status({ dryRun: true }));
    await h.respond('config', { success: false, error: 'link lost' });
    await h.respond('status', { success: false, error: 'link lost' });
    assert.strictEqual(h.get('raLearningMode').checked, true);
}

async function cannotAct() {
    for (const [reason, line] of [
        ['service_mode', 'Paused by Service Mode. Your car will not lock or unlock.'],
        ['low_battery', 'Paused: the battery is low. Your car will not lock or unlock.'],
        ['car_on_only', 'Not working: Sentry is set to run only while the car is on.'],
        ['di5_keep_alive_off', 'Not working: your car will not lock or unlock once it is off.']
    ]) assert.strictEqual((await loaded({}, { blockedBy: reason })).state(), line);
    assert.ok(/^Practice only/.test((await loaded({ dryRun: true })).state()));
    assert.strictEqual((await loaded({ keepBluetoothOn: false })).state(), "Your phone won't work yet.");
    // The key cannot stand in for the phone when its detector stopped too.
    assert.strictEqual((await loaded({ keepBluetoothOn: false, keyFobEnabled: true }, { keyFob: { reason: 'collector_stale' } })).state(), 'Not working right now.');
    // Nor when it does nothing: practice only, or neither unlocks nor locks.
    for (const extra of [{ dryRun: true }, { unlockEnabled: false }]) assert.strictEqual((await loaded(Object.assign({ keepBluetoothOn: false, keyFobEnabled: true }, extra),
        { keyFob: { active: true } })).state(), "Your phone won't work yet.");
    assert.strictEqual((await loaded({}, { runtime: { collectorFresh: true, bluetoothRuntime: { safeZoneDisabled: true } } })).state(),
        'Unlocking is paused by your safe zones.');
}

async function keyLockedInside() {
    const inside = { keyFob: { keyInsideLocked: true, active: true } };
    let f = await loaded({ keyFobEnabled: true }, inside);
    assert.strictEqual(f.state(), 'Your key is locked inside. Open the car with your phone.');
    assert.strictEqual(f.get('raSimpleKey').disabled, true, 'turning the key off would erase the warning');
    // The phone is offered only when it can open the car.
    for (const top of [{ safeZones: { unlock: { allowed: false } } }, { devices: [{ address: B }] }, { blockedBy: 'service_mode' }]) {
        f = await loaded({ keyFobEnabled: true }, Object.assign({}, inside, top));
        assert.strictEqual(f.state(), 'Your key is locked inside. Use a spare key or the BYD app.');
    }
    // The car stops updating this once proximity is off.
    assert.strictEqual((await loaded({ enabled: false, keyFobEnabled: true }, inside)).state(), 'Off.');
}

async function lastCommand() {
    const tried = (action, result, reasonKey) => ({ lastAction: { action, status: result, reason: 'Why', reasonKey, timestampMs: Date.now() - 1 } });
    let f = await loaded({}, tried('lock', 'blocked', 'phones_must_confirm_away'));
    assert.ok(/^Not locked at/.test(f.state()), f.state());
    assert.strictEqual(f.get('raSimpleFixText').textContent, 'Why. Check your car.');
    f = await loaded({}, tried('lock', 'blocked', 'cooldown_active'));
    assert.strictEqual(f.state(), 'On. Unlocks and locks your parked car.');
}

(async () => {
    for (const test of [beforeFirstStatus, ownKeysOnly, dialogs, keepBluetoothOn, keepAwake, changedRowsAreTagged, offlineReason, graceStartsAgain, changedElsewhere, backAfterAnOutage,
        phonesKeepTheirCalibration, refusedByTheCar, unsavedEditsAreKept, cannotAct, keyLockedInside, lastCommand]) await test();
    console.log('remote access simple harness: ok');
})().catch(e => { console.error(e); process.exit(1); });
