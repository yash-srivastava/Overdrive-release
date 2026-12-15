'use strict';

// Exercise the real inline methods with a deterministic clock and deferred replies.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const page = fs.readFileSync(path.resolve(__dirname, '../../main/assets/web/local/index.html'), 'utf8');
const methods = page.match(/^            (?:init|refresh)SecurityDigest: function\(\) \{[\s\S]*?^            \},$/gm);
assert.equal(methods.length, 2);
assert.equal((page.match(/BYD\.dashboard\.initSecurityDigest\(\);/g) || []).length, 1);
assert.doesNotMatch(page, /\b(?:dash|BYD\.dashboard)\.refreshSecurityDigest\(\)/);

function fixture(hidden, offline = true) {
    const requests = [];
    const el = { classList: { add() {}, remove() {} } };
    const listeners = {};
    let timer, now = 0, offset = 0, id = 0;
    const listen = (event, fn) => { listeners[event] = fn; };
    const document = { hidden, addEventListener: listen, getElementById: () => el };
    const BYD = {
        i18n: { t: (key, vars) => vars ? String(vars.n) : 'none' },
        offline: offline && { onReconnect: fn => listen('reconnect', fn) }
    };
    vm.runInNewContext('BYD.dashboard = { ' + methods.join('\n') + ' }; BYD.dashboard.initSecurityDigest();', {
        BYD, document, window: { addEventListener: listen },
        Date: { now: () => now + offset }, performance: { now: () => now },
        fetch(url) {
            assert.equal(url, '/api/recordings/stats');
            assert.equal(document.hidden, false);
            return new Promise(resolve => requests.push({ at: now, resolve }));
        },
        setTimeout(fn, delay) {
            assert.equal(timer, undefined, 'only one pending timer');
            assert(delay > 0 && delay <= 60000);
            timer = { id: id++, fn, due: now + delay };
            return timer.id;
        },
        clearTimeout(handle) { if (timer && timer.id === handle) timer = undefined; }
    });
    return {
        events: listeners, requests, document, el,
        times() { return requests.map(r => r.at); },
        deadline() { return timer && timer.due; },
        adjustClock(by) { offset += by; },
        move(t) { now = t; },
        show(visible) { document.hidden = !visible; listeners.visibilitychange(); },
        tick() { const current = timer; timer = undefined; now = current.due; current.fn(); },
        async finish(index, data) {
            requests[index].resolve({ json: () => Promise.resolve(data) });
            await new Promise(resolve => setImmediate(resolve));
        }
    };
}

(async () => {
    const f = fixture(false);
    f.events.pageshow();
    for (let i = 1; i < 100; i++) {
        f.move(i * 500);
        f.show(false);
        assert.equal(f.deadline(), undefined);
        f.show(true);
        f.events.focus();
        assert.equal(f.deadline(), 60000);
    }
    assert.deepEqual(f.times(), [0]);
    f.tick();
    f.show(false);
    f.move(660000);
    assert.equal(f.deadline(), undefined);
    f.show(true);
    f.events.pageshow();
    f.events.focus();
    assert.deepEqual(f.times(), [0, 60000, 660000]);
    f.show(false);
    f.events.reconnect();
    f.events.reconnect();
    f.move(661000);
    f.show(true);
    f.events.reconnect();
    assert.deepEqual(f.times(), [0, 60000, 660000, 661000, 661000]);
    const success = n => ({ success: true, byType: { sentry: { todayCount: n }, proximity: { todayCount: 0 } } });
    await f.finish(4, success(5));
    await f.finish(2, success(1));
    assert.equal(f.el.textContent, '5');
    f.tick();
    await f.finish(5, { indexUnavailable: true });
    assert.equal(f.el.textContent, '--');
    f.tick();
    await f.finish(6, success(0));
    assert.equal(f.el.textContent, 'none');

    const c = fixture(false);
    c.move(40000);
    c.adjustClock(-30000);
    c.events.focus();
    assert.equal(c.deadline(), 60000);
    c.tick();
    c.adjustClock(86400000);
    c.events.pageshow();
    assert.deepEqual(c.times(), [0, 60000]);
    assert.equal(c.deadline(), 120000);

    const b = fixture(true, false);
    assert.equal(b.deadline(), undefined);
    b.document.hidden = false;
    b.move(200000);
    b.events.pageshow();
    b.events.focus();
    assert.deepEqual(b.times(), [200000]);
    b.document.hidden = true;
    b.tick();
    assert.equal(b.deadline(), undefined);
    b.move(1000);
    b.show(true);
    assert.deepEqual(b.times(), [200000, 1000]);
    console.log('Dashboard digest visibility and reconnect checks passed.');
})().catch(err => { console.error(err); process.exitCode = 1; });
