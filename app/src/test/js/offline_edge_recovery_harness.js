const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = fs.readFileSync(path.join(__dirname, '../../main/assets/web/local/sw.js'), 'utf8');
const tick = () => new Promise(resolve => setImmediate(resolve));
function scenario() {
    const timers = [], messages = [], requests = new Map(), lookups = [];
    let seq = 0;
    const context = vm.createContext({
        self: { addEventListener() {}, clients: { matchAll: () => new Promise(resolve => lookups.push(resolve)) } },
        setTimeout: (fn, delay) => { timers.push({ fn, delay }); },
        fetch: request => new Promise(resolve => requests.set(request.id, resolve)),
        // Same millisecond for all replies: ordering cannot rely on wall-clock precision.
        Date: { now: () => 100000 }
    });
    vm.runInContext(source, context);
    const run = code => vm.runInContext(code, context);
    const client = { postMessage: msg => messages.push(msg.type) };
    const edge = { status: 200, headers: { has: () => false, get: () => 'text/html' } };
    const live = { status: 200, headers: { has: n => n === 'X-OverDrive',
        get: n => n === 'X-OverDrive' ? '1' : 'application/json' } };
    const start = kind => {
        const id = ++seq;
        return { id, promise: run(`watchFetch({waitUntil() {}}, {id: ${id}}, '${kind}')`) };
    };
    const finish = async (request, response) => { requests.get(request.id)(response); return request.promise; };
    const late = outcome => { context.outcome = outcome; return run("lateReply(outcome, '', 'page', false, 0)"); };
    return { timers, messages, lookups, client, edge, live, run, start, finish, late };
}
(async () => {
    // An old navigation returns an interstitial after /status already recovered.
    const a = scenario();
    const old = a.start('page');
    const status = a.start('data');
    await a.finish(status, a.live);
    assert.equal(await a.late(await a.finish(old, a.edge)), null);
    assert.equal(a.run('edgePageActive()'), false);
    assert.deepEqual(a.messages, []);
    assert.equal(a.timers.length, 0);

    // A genuine edge page still notifies immediately and at both retry times.
    const b = scenario();
    const notify = b.late(await b.finish(b.start('page'), b.edge));
    assert.equal(b.run('edgePageActive()'), true);
    assert.deepEqual(b.timers.map(t => t.delay), [1000, 3000]);
    b.lookups.shift()([b.client]);
    await tick();
    for (const timer of b.timers) {
        timer.fn();
        await tick();
        b.lookups.shift()([b.client]);
        await tick();
    }
    await notify;
    assert.deepEqual(b.messages, ['od-edge-page', 'od-edge-page', 'od-edge-page']);

    // Recovery while the immediate client lookup is pending cancels all notifications.
    const c = scenario();
    const canceled = c.late(await c.finish(c.start('page'), c.edge));
    await c.finish(c.start('data'), c.live);
    c.lookups.shift()([c.client]);
    for (const timer of c.timers) timer.fn();
    await canceled;
    assert.equal(c.run('edgePageActive()'), false);
    assert.equal(c.lookups.length, 0);
    assert.deepEqual(c.messages, []);

    // If the initial message was sent, recovery still stops both delayed repeats.
    const d = scenario();
    const repeated = d.late(await d.finish(d.start('page'), d.edge));
    d.lookups.shift()([d.client]);
    await tick();
    await d.finish(d.start('data'), d.live);
    for (const timer of d.timers) timer.fn();
    await repeated;
    assert.deepEqual(d.messages, ['od-edge-page']);
    console.log('Offline edge recovery regression checks passed');
})().catch(error => { console.error(error); process.exitCode = 1; });
