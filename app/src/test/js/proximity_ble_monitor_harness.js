// Exercise the actual foreground BLE controller with a mocked API and clock.
'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = fs.readFileSync(path.join(__dirname, '../../main/assets/web/shared/remote-access.js'), 'utf8');
const marker = 'return { init: init, pause: pause, resume: resume, updateBluetoothStatus: updateBluetoothStatus };';
assert.ok(source.includes(marker));
const uuid = '12345678-1234-1234-1234-123456789abc';
const settle = () => new Promise(resolve => setImmediate(resolve));

function fixture(repeat = true) {
    const nodes = {};
    const document = { hidden: false, getElementById(id) {
        return nodes[id] || (nodes[id] = { checked: false, disabled: false, value: '', textContent: '',
            setAttribute() {}, removeAttribute() {}, classList: { toggle() {} } });
    } };
    const get = id => document.getElementById(id);
    get('raBleProbeUuid').value = uuid;
    get('raBleProbeRepeat').checked = repeat;
    get('raAdvancedMode').checked = true;
    const requests = [], timers = new Map();
    let nextTimer = 0;
    const context = { document, window: {},
        setTimeout(fn, delay) { const id = ++nextTimer; timers.set(id, { fn, delay }); return id; },
        clearTimeout(id) { timers.delete(id); },
        fetch(url, options) { return new Promise((resolve, reject) => requests.push({ url, options, resolve, reject })); }
    };
    vm.runInNewContext(source.replace(marker, 'renderBluetoothStatus = updateRulesSummary = renderPhoneMarkers = renderRoster = function () {};' +
        'renderKeyFobStatus = keyFobView;' +
        'return { runBleProbe, stopBleProbe, updateAdvancedView, renderSignal, state };'), context);
    const page = context.RemoteAccess;
    return { page, get, document, requests, timers,
        result: () => get('raBleProbeResult').textContent,
        tick() {
            assert.equal(timers.size, 1);
            const [id, timer] = timers.entries().next().value;
            assert.equal(timer.delay, 11000);
            timers.delete(id); timer.fn();
        },
        async respond(data, status = 200) {
            requests[requests.length - 1].resolve({ ok: status === 200, status, json: () => Promise.resolve(data) });
            await settle();
        }
    };
}

(async () => {
    const f = fixture();
    f.page.runBleProbe();
    assert.equal(f.requests.length, 1);
    assert.equal(f.requests[0].url, '/api/remote-access/ble-probe');
    assert.equal(f.requests[0].options.method, 'POST');
    assert.deepEqual(JSON.parse(f.requests[0].options.body), { serviceUuid: uuid });
    assert.equal(f.get('raBleProbeBtn').textContent, 'Stop');
    assert.equal(f.get('raBleProbeUuid').disabled, true);
    await f.respond({ status: 'observed', rssi: -63, sampleCount: 4 });
    assert.match(f.result(), /-63 dBm.*4 matching readings.*identity unverified/);
    f.tick();
    assert.equal(f.requests.length, 2);
    await f.respond({ status: 'no_signal' });
    assert.match(f.result(), /presence is unknown/);
    f.tick();
    await f.respond({ status: 'busy' });
    assert.equal(f.timers.size, 0);
    assert.equal(f.get('raBleProbeUuid').disabled, false);

    const single = fixture(false);
    single.page.runBleProbe();
    await single.respond({ status: 'observed', rssi: -55, sampleCount: 2 });
    assert.equal(single.timers.size, 0);
    assert.equal(single.get('raBleProbeBtn').textContent, 'Scan for 5 s');

    const stopped = fixture();
    stopped.page.runBleProbe();
    stopped.page.runBleProbe(); // Stop during an in-flight scan.
    assert.match(stopped.result(), /stopped.*unknown/i);
    assert.equal(stopped.get('raBleProbeBtn').disabled, true);
    stopped.page.runBleProbe();
    assert.equal(stopped.requests.length, 1);
    await stopped.respond({ status: 'observed', rssi: -30, sampleCount: 9 });
    assert.match(stopped.result(), /stopped.*unknown/i);
    assert.equal(stopped.timers.size, 0);
    assert.equal(stopped.get('raBleProbeBtn').disabled, false);

    const advanced = fixture();
    advanced.page.runBleProbe();
    await advanced.respond({ status: 'no_signal' });
    advanced.get('raAdvancedMode').checked = false;
    advanced.page.updateAdvancedView();
    assert.equal(advanced.timers.size, 0);
    assert.match(advanced.result(), /stopped.*unknown/i);

    for (const block of [f => { f.document.hidden = true; }, f => { f.page.state.paused = true; },
        f => { f.get('raMasterToggle').checked = true; }]) {
        const blocked = fixture();
        blocked.page.runBleProbe();
        await blocked.respond({ status: 'no_signal' });
        block(blocked);
        blocked.tick();
        assert.equal(blocked.requests.length, 1);
        assert.match(blocked.result(), /stopped.*unknown/i);
    }
    const fobOnly = fixture();
    fobOnly.page.state.enabled = true;
    fobOnly.page.state.config = { keyFobEnabled: true, phones: [{ enabled: false }] };
    fobOnly.get('raMasterToggle').checked = true;
    fobOnly.page.runBleProbe();
    assert.equal(fobOnly.requests.length, 1);
    await fobOnly.respond({ status: 'observed', rssi: -62, sampleCount: 3 });
    assert.match(fobOnly.result(), /identity unverified/);
    fobOnly.tick();
    assert.equal(fobOnly.requests.length, 2);
    // A phone becomes enabled during the scan: discard the result and stop.
    fobOnly.page.state.config.phones[0].enabled = true;
    await fobOnly.respond({ status: 'observed', rssi: -30, sampleCount: 7 });
    assert.match(fobOnly.result(), /stopped.*unknown/i);
    assert.equal(fobOnly.timers.size, 0);
    fobOnly.page.runBleProbe();
    assert.equal(fobOnly.requests.length, 2);

    const paused = fixture();
    paused.page.state.enabled = true;
    paused.page.state.config = { keyFobEnabled: true, phones: [] };
    paused.get('raMasterToggle').checked = true;
    paused.page.runBleProbe();
    await paused.respond({ status: 'monitoring_on' });
    assert.match(paused.result(), /phone collector to stop/);
    assert.equal(paused.timers.size, 0);

    const denied = fixture();
    denied.page.runBleProbe();
    await denied.respond({ success: false }, 403);
    assert.match(denied.result(), /car's screen/);
    assert.equal(denied.timers.size, 0);
    // Exercise the setup handler without starting the page's live subscription.
    const setupNodes = {};
    const setupDocument = { getElementById(id) {
        return setupNodes[id] || (setupNodes[id] = { checked: false });
    } };
    let renderCalls = 0, dirtyCalls = 0;
    const setupContext = { document: setupDocument, window: {},
        fetch() { throw new Error('Setup must not send requests before Save'); },
        onRender() { renderCalls++; }, onDirty() { dirtyCalls++; } };
    vm.runInNewContext(source.replace(marker,
        'renderDevices = onRender; renderSignal = onRender; markDirty = onDirty;' +
        'return { prepareKeyFobOnly, keyFobOnlySetupAvailable, state };'), setupContext);
    const setup = setupContext.RemoteAccess;
    const first = { address: 'phone-a', enabled: true, nearThreshold: -40, awayThreshold: -65 };
    const second = { address: 'phone-b', enabled: false, nearThreshold: -42, awayThreshold: -70 };
    setup.state.phones = [first, second];
    setup.state.status = { capabilities: { keyFob: true } };
    const setupGet = id => setupDocument.getElementById(id);
    setupGet('raKeepBluetoothOn').checked = true;
    setupGet('raUnlockOnArrival').checked = true;
    for (const blocked of [
        () => { setup.state.ready = false; },
        () => { setup.state.ready = true; setup.state.status.capabilities.keyFob = false; },
        () => { setup.state.status.capabilities.keyFob = true; setup.state.saving = true; }
    ]) {
        blocked();
        assert.equal(setup.keyFobOnlySetupAvailable(), false);
        setup.prepareKeyFobOnly();
        assert.equal(first.enabled, true);
        assert.equal(dirtyCalls, 0);
    }
    setup.state.saving = false;
    assert.equal(setup.keyFobOnlySetupAvailable(), true);
    setup.prepareKeyFobOnly();
    assert.deepEqual(first, { address: 'phone-a', enabled: false, nearThreshold: -40, awayThreshold: -65 });
    assert.deepEqual(second, { address: 'phone-b', enabled: false, nearThreshold: -42, awayThreshold: -70 });
    assert.equal(setupGet('raKeyFobEnabled').checked, true);
    assert.equal(setupGet('raLearningMode').checked, true);
    assert.equal(setupGet('raKeepBluetoothOn').checked, true);
    assert.equal(setupGet('raUnlockOnArrival').checked, true);
    assert.equal(setupGet('raLockOnDeparture').checked, false);
    assert.equal(setupGet('raKeyFobLockEnabled').checked, false);
    assert.equal(setup.state.enabled, false);
    assert.equal(dirtyCalls, 1);
    assert.equal(renderCalls, 2);

    const invalid = fixture();
    invalid.get('raBleProbeUuid').value = 'bad';
    invalid.page.runBleProbe();
    assert.equal(invalid.requests.length, 0);
    console.log('Connectionless BLE monitoring lifecycle passed');
})().catch(error => { console.error(error); process.exitCode = 1; });

// A live status stream alone does not establish a registered keyfob receiver.
{
    const { page, get } = fixture();
    const fob = { reason: 'vehicle_on_only' };
    page.state.enabled = true;
    page.state.config = { keyFobEnabled: true, phones: [] };
    page.state.status = { keyFob: fob, runtime: {} };
    get('raKeyFobEnabled').checked = true;
    function checkTitle(expected) {
        page.renderSignal();
        assert.equal(get('raSignalTitle').textContent, expected);
    }
    checkTitle('Keyfob monitoring paused');
    assert.match(get('raMasterDetail').textContent, /operating mode and battery cutoff/);
    fob.reason = 'vehicle_not_off';
    checkTitle('Waiting for power off');
    fob.reason = 'vehicle_not_locked';
    checkTitle('Waiting for vehicle lock');
    Object.assign(fob, { active: true, registered: true, tableRegistered: false, reason: 'collector_stale' });
    checkTitle('Updates stopped');
    fob.tableRegistered = true;
    fob.reason = 'listening';
    checkTitle('Monitoring your keyfob');
    assert.match(get('raMasterDetail').textContent, /^Monitoring keyfob events/);
    page.state.enabled = false;
    checkTitle('Monitoring is disabled');
    page.state.enabled = true;
    page.state.status.runtime.active = true;
    page.state.config.keepBluetoothOn = true;
    page.state.config.phones = [{ enabled: true, address: '00:11:22:33:44:55' }];
    page.renderSignal();
    assert.match(get('raMasterDetail').textContent, /^Monitoring approved phones and keyfob events/);
    fob.registered = false;
    page.renderSignal();
    assert.match(get('raMasterDetail').textContent, /^Monitoring approved phones\./);
}
