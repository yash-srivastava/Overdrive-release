const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const html = fs.readFileSync(path.join(__dirname, '../../main/assets/web/local/index.html'), 'utf8');
const start = html.indexOf('            renderParkingDrain: function(');
const end = html.indexOf('            initAiInsight:', start);
assert.ok(start >= 0 && end > start);
const events = {}, timers = new Map(), pending = [];
const node = { hidden: true, textContent: '' };
let seq = 0;
const document = { hidden: true, getElementById: () => node,
    addEventListener: (name, fn) => { events[name] = fn; } };
const context = { document, window: { addEventListener: (name, fn) => { events[name] = fn; } },
    BYD: { units: { num: n => n.toFixed(1) }, i18n: { t: key => key, onChange() {} } },
    setInterval() {}, setTimeout: fn => { timers.set(++seq, fn); return seq; },
    clearTimeout: id => timers.delete(id),
    fetch: url => new Promise(resolve => pending.push({ url, resolve })) };
const dash = vm.runInNewContext('({' + html.slice(start, end) + '})', context);
const tick = () => new Promise(resolve => setImmediate(resolve));
const reply = (req, payload) => req.resolve({ ok: true, json: () => Promise.resolve(payload) });
const delta = n => ({ success: true, current: { open: true, startedMs: Date.now() - 3600000,
    energy: { live: true, socDelta: -n, kwh: -0.1 } } });
(async () => {
    dash.initParkingDrain();
    await tick();
    assert.equal(pending.length, 0);
    document.hidden = false;
    events.focus();
    events.pageshow();
    await tick();
    assert.equal(pending.length, 1);
    const old = pending.shift();
    assert.equal(old.url, '/api/parking/current');
    // No AbortController: timeout must still release the single-flight guard.
    [...timers.values()][0]();
    await tick();
    assert.equal(dash.parkingDrainRequest, null);
    events.pageshow();
    await tick();
    reply(pending.shift(), delta(1));
    await tick();
    assert.equal(node.hidden, false);
    assert.equal(node.textContent, 'Used 1.0% while parked (≈0.1 kWh)');
    reply(old, delta(9));
    await tick();
    assert.equal(node.textContent, 'Used 1.0% while parked (≈0.1 kWh)');
    assert.equal(timers.size, 0);
    events.visibilitychange();
    await tick();
    reply(pending.shift(), { success: true });
    await tick();
    const fallback = pending.shift();
    assert.match(fallback.url, /parking-delta/);
    reply(fallback, { onTs: Date.now(), deltaSoc: -2 });
    await tick();
    assert.equal(node.textContent, 'Used 2.0% while parked');
    console.log('Parking drain dashboard lifecycle checks passed');
})().catch(error => { console.error(error); process.exitCode = 1; });
