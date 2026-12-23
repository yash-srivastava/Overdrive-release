'use strict';

// Run with node app/src/test/js/remote_access_save_guard_harness.js.
// The real Proximity script: nothing is edited or sent before the first status, and Save says when
// the car keeps the rules but leaves the master switch off.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const web = path.join(__dirname, '../../main/assets/web');
const source = fs.readFileSync(path.join(web, 'shared/remote-access.js'), 'utf8');
const html = fs.readFileSync(path.join(web, 'local/remote-access.html'), 'utf8');
const settle = () => new Promise(resolve => setImmediate(resolve));

function el() {
    const node = { checked: false, hidden: false, disabled: false, textContent: '', children: [], on: {}, style: {},
        classList: { toggle() {}, add() {}, remove() {} },
        addEventListener(type, fn) { this.on[type] = fn; },
        appendChild(child) { this.children.push(child); },
        removeChild(child) { this.children.splice(this.children.indexOf(child), 1); },
        setAttribute() {}, removeAttribute() {}, getAttribute: () => null };
    // Like the DOM, a value reads back as a string.
    let value = '';
    Object.defineProperty(node, 'value', { get: () => value, set: next => { value = String(next); } });
    Object.defineProperty(node, 'firstChild', { get: () => node.children[0] || null });
    return node;
}

// Elements start with the page's own HTML defaults.
function fixture() {
    const nodes = {};
    for (const [tag] of html.matchAll(/<(?:input|select|button)\b[^>]*\bid="[^"]+"[^>]*>/g)) {
        const attr = name => (tag.match(new RegExp('\\s' + name + '="([^"]*)"')) || [])[1];
        const node = nodes[attr('id')] = el();
        const bare = tag.replace(/="[^"]*"/g, '');
        node.tagName = tag.slice(1).split(/\s/)[0].toUpperCase();
        node.type = attr('type');
        node.value = attr('value') || '';
        node.checked = /\schecked\b/.test(bare);
        node.disabled = /\sdisabled\b/.test(bare);
    }
    const requests = [], toasts = [];
    const get = id => nodes[id] || (nodes[id] = el());
    const context = {
        document: { hidden: false, getElementById: get, createElement: el, addEventListener() {},
            documentElement: { getAttribute: () => null } },
        addEventListener() {},
        setTimeout: () => 1, clearTimeout() {}, setInterval: () => 1, clearInterval() {},
        XMLHttpRequest: function () { this.open = this.send = this.abort = this.setRequestHeader = () => {}; },
        BYD: { utils: { toast: message => toasts.push(message) } },
        fetch: (url, options) => new Promise(resolve => requests.push({ url, options, resolve }))
    };
    context.window = context;
    vm.runInNewContext(source, context);
    context.RemoteAccess.init();
    return { get, toasts,
        posts: () => requests.filter(r => r.options.method === 'POST'),
        async respond(url, data) {
            const request = requests.filter(r => r.url === url).pop();
            request.resolve({ ok: true, status: 200, json: () => Promise.resolve(data) });
            await settle();
        },
        fire(id, type) { get(id).on[type]({ preventDefault() {} }); },
        submit() { this.fire('raSettingsForm', 'submit'); }
    };
}

function status(extra, events) {
    const config = Object.assign({ enabled: false, dryRun: false, unlockEnabled: true, lockEnabled: true,
        keepBluetoothOn: true, advancedMode: false, windowMs: 9000,
        phones: [{ address: 'AA:BB:CC:DD:EE:01', name: 'Phone', enabled: true, nearThreshold: -40, awayThreshold: -60 }],
        deviceAddress: 'AA:BB:CC:DD:EE:01' }, extra);
    return { success: true, config, savedConfig: config, events: events || [] };
}

async function beforeFirstStatus() {
    const f = fixture();
    // Handlers are fired even on controls the HTML keeps disabled until the status arrives: defensive.
    f.get('raLearningMode').checked = false;
    f.fire('raLearningMode', 'change');
    f.fire('raNotifyPush', 'change');
    f.fire('raNearWindowSeconds', 'input');
    f.fire('raUnlockOnArrival', 'change');
    f.fire('raAdvancedMode', 'change');
    f.fire('raKeyFobEnabled', 'change');
    f.fire('raKeyFobOnlySetup', 'click');
    f.fire('raFastUnlockDefaults', 'click');
    f.fire('raAddPhoneBtn', 'click');
    f.fire('raKeepBluetoothOn', 'change');
    f.submit();
    f.get('raKeyFobEnabled').checked = true;
    f.get('raMasterToggle').checked = true;
    f.fire('raMasterToggle', 'change');
    f.get('raMasterToggle').checked = false;
    f.fire('raMasterToggle', 'change');
    assert.strictEqual(f.posts().length, 0, 'nothing is sent before the first status');
    assert.strictEqual(f.get('raSaveState').textContent, '', 'nothing is unsaved before the first status');

    await f.respond('/api/remote-access/status', status());
    for (const [id, checked] of [['raUnlockOnArrival', true], ['raLockOnDeparture', true],
        ['raLearningMode', false], ['raKeyFobEnabled', false], ['raMasterToggle', false]])
        assert.strictEqual(f.get(id).checked, checked, id + ' shows the server value');
    f.submit();
    const sent = JSON.parse(f.posts()[0].options.body);
    assert.strictEqual(sent.phones.length, 1, 'the saved phone is kept');
    assert.strictEqual(sent.unlockEnabled && sent.lockEnabled, true, 'the saved rules are kept');
    assert.strictEqual(sent.windowMs, 9000, 'the saved timing is kept');
}

// The reported case on its own: one early change, then Save once the status is in.
async function earlyChange() {
    const f = fixture();
    f.fire('raLearningMode', 'change');
    await f.respond('/api/remote-access/status', status());
    f.submit();
    const sent = JSON.parse(f.posts()[0].options.body);
    assert.strictEqual(sent.phones.length, 1, 'an early change keeps the saved phone');
    assert.strictEqual(sent.unlockEnabled && sent.lockEnabled, true, 'an early change keeps the saved rules');
}

async function saveReply(masterOn, replyOn, events) {
    const f = fixture();
    await f.respond('/api/remote-access/status', status({ enabled: masterOn }));
    f.submit();
    await f.respond('/api/remote-access/config', status({ enabled: replyOn }, events));
    return f;
}

async function enableMaster(f) {
    f.get('raMasterToggle').checked = true;
    f.fire('raMasterToggle', 'change');
    await f.respond('/api/remote-access/config', status({ enabled: true }));
}

// A Save that never reached the car keeps its reason: the master switch does not send those rules.
async function failedSaveThenEnable() {
    const f = fixture();
    await f.respond('/api/remote-access/status', status());
    f.fire('raLearningMode', 'change');
    f.submit();
    await f.respond('/api/remote-access/config', { success: false, error: 'link lost' });
    await enableMaster(f);
    assert.strictEqual(f.get('raSaveError').textContent, 'link lost');
    assert.strictEqual(f.get('raSaveError').hidden, false, 'the failed Save stays explained');
}

async function unappliedSave() {
    const reason = 'Monitoring could not start; master switch is off';
    for (const [events, shown] of [
        [[{ type: 'error', message: reason }], reason],
        [[], 'Proximity access could not start and remains disabled.']
    ]) {
        const f = await saveReply(true, false, events);
        assert.deepStrictEqual(f.toasts, [], 'no success toast when the car turned the master off');
        for (const id of ['raError', 'raSaveError']) {
            assert.strictEqual(f.get(id).textContent, shown, id);
            assert.strictEqual(f.get(id).hidden, false, id);
        }
        assert.strictEqual(f.get('raSaveState').textContent, 'Saved on the vehicle');
        assert.strictEqual(f.get('raMasterToggle').checked, false);
        // Turning the master on afterwards removes the old reason beside Save, edited since or not.
        f.fire('raLearningMode', 'change');
        await enableMaster(f);
        assert.strictEqual(f.get('raSaveError').hidden, true);
    }

    // Saved as asked, with the master on or off: the usual confirmation.
    for (const on of [true, false]) {
        const f = await saveReply(on, on);
        assert.deepStrictEqual(f.toasts, ['Proximity rules saved'], 'master ' + on);
        assert.strictEqual(f.get('raError').hidden, true);
        assert.strictEqual(f.get('raSaveError').hidden, true);
    }
}

async function main() {
    await earlyChange();
    await beforeFirstStatus();
    await unappliedSave();
    await failedSaveThenEnable();
    console.log('remote access save guard harness: ok');
}

main().catch(e => { console.error(e); process.exit(1); });
