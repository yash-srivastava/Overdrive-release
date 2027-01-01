// Run: node app/src/test/js/live_view_quality_load_harness.js
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const web = path.join(__dirname, '../../main/assets/web');
const page = fs.readFileSync(path.join(web, 'local/live-view.html'), 'utf8');
const shared = fs.readFileSync(path.join(web, 'shared/stream.js'), 'utf8');
function section(first, last) {
    const start = page.indexOf(first);
    const end = page.indexOf(last, start);
    assert(start >= 0 && end > start);
    return page.slice(start, end);
}
const selector = section('BYD.stream.currentViewMode = 0;', '/**\n         * Drives the centred overlay');
const boot = section('async function loadSavedStreamQuality()', '// Gate the OEM Dashcam');
const fps = { ULTRA_LOW: 5, LOW: 8, MEDIUM: 10, HIGH: 12, ULTRA_HIGH: 15, SMOOTH: 25, MAX: 30 };
const options = Object.keys(fps).map(id => ({ id, fps: fps[id] }));
const noop = () => {};
const flush = () => new Promise(resolve => setImmediate(resolve));

function load({ current = 'HIGH', dilink5 = false, faults = [], hold = false, noFetch = false, beforeReply } = {}) {
    const calls = [], starts = [], players = [];
    let release, reads = 0, busy = true, loading = true;
    const pending = new Promise(resolve => { release = resolve; });
    const select = { value: 'MEDIUM' };
    const menu = {
        classList: { remove(name) { if (name === 'is-loading') loading = false; } },
        removeAttribute(name) { if (name === 'aria-busy') busy = false; }
    };
    const elements = { qualitySelector: select, qualityMenu: menu,
        hw_player: { classList: { add: noop, remove: noop }, style: { removeProperty: noop }, play: async () => {} } };
    const ctx = vm.createContext({
        document: { hidden: false, addEventListener: noop,
            querySelectorAll: () => [], getElementById: id => elements[id] || null },
        location: { protocol: 'http:', host: 'test.invalid' }, navigator: { userAgent: 'test' },
        console: { log: noop, warn: noop, error: noop }, setInterval: noop, clearInterval: noop,
        MediaSource: {}, JMuxer: class {
            constructor(opts) { players.push(opts.fps); Promise.resolve().then(() => opts.onReady()); }
            destroy() {}
        },
        WebSocket: class { close() {} },
        SurvSettings: { initHeatmapOnly: noop },
        BYD: { i18n: { init: async () => {}, t: k => k }, core: { init: noop }, map: { init: noop },
            cabinListener: { init: noop }, qualityMenu: { sync: noop, init() {
                starts.push([select.value, ctx.BYD.stream.activeFps, busy, loading]);
            } } }
    });
    ctx.window = ctx;
    if (!noFetch) ctx.fetch = async url => {
        const route = url.split('?')[0].replace('/api/stream/', '');
        calls.push(route);
        if (route === 'quality') {
            const fault = faults[reads++];
            if (hold && reads === 1) await pending;
            if (fault === 'network') throw new Error('test network failure');
            return { ok: fault !== 'http', json: async () => {
                if (fault === 'json') throw new Error('test parse failure');
                return { success: fault !== 'rejected', current: fault === 'empty' ? '' : current,
                    options: fault === 'legacy' ? undefined : options };
            } };
        }
        if (beforeReply) await beforeReply(route);
        const quality = route.split('/')[1];
        return { ok: true, json: async () => ({ success: true, dilink5, fps: fps[quality] }) };
    };
    vm.runInContext(shared, ctx);
    vm.runInContext(selector, ctx);
    const stream = ctx.BYD.stream;
    Object.assign(stream, { updateBroadwayAbButton: noop, setStagePhase: noop, updateConnectionStatus: noop });
    const ready = vm.runInContext(boot, ctx);
    return {
        ready, stream, calls, players, starts, select, release,
        check(expected, firstFps = fps[expected]) {
            assert.deepEqual(starts, [[expected, firstFps, false, false]]);
            assert.equal(stream.selectedQuality, expected);
            assert.equal(select.value, expected);
            assert.equal(stream.isDiLink5, dilink5);
            assert.deepEqual(players, [fps[expected]]);
            assert.deepEqual(calls.slice(-3), ['quality/' + expected, 'view/0', 'enable']);
        }
    };
}

async function earlySelection(beforeInit, retry) {
    const f = load({ current: 'HIGH', hold: true, faults: retry ? ['network'] : [] });
    if (!beforeInit) await flush();
    const first = f.stream.selectCamera(1);
    const latest = f.stream.selectCamera(3);
    await flush();
    assert.deepEqual(f.calls, ['quality']);
    f.release();
    await Promise.all([first, latest, f.ready]);
    assert.deepEqual(f.calls, [
        'quality', ...(retry ? ['quality'] : []), 'quality/HIGH', 'view/3', 'enable'
    ]);
    assert.deepEqual(f.players, [12]);
    assert.equal(f.stream.confirmedViewMode, 3);
}

async function lateStartupReply(fail) {
    let release;
    const pending = new Promise(resolve => { release = resolve; });
    const f = load({ current: 'MEDIUM', async beforeReply(route) {
        if (route === 'quality/MEDIUM') {
            await pending;
            if (fail) throw new Error('test network failure');
        }
        // Deliver the older reply just before the new decoder is constructed.
        if (route === 'enable') await f.ready;
    } });
    await flush();
    f.select.value = 'HIGH';
    await f.stream.setQuality('HIGH');
    await flush();
    assert.equal(f.calls.at(-1), 'enable');
    assert.deepEqual(f.players, []);
    release();
    await f.ready;
    await flush();
    assert.deepEqual(f.players, [12]);
    assert.equal(f.stream.activeFps, 12);
    assert.deepEqual(f.calls, [
        'quality', 'quality/MEDIUM', 'quality/HIGH', 'quality/HIGH', 'view/0', 'enable'
    ]);
}

async function test() {
    for (const fail of [false, true]) await lateStartupReply(fail);

    for (const beforeInit of [false, true]) {
        for (const retry of [false, true]) await earlySelection(beforeInit, retry);
    }

    for (const current of Object.keys(fps)) for (const dilink5 of [false, true]) {
        const f = load({ current, dilink5 });
        await f.ready;
        assert.deepEqual(f.calls, ['quality', 'quality/' + current, 'view/0', 'enable']);
        f.check(current);
    }

    for (const fault of ['network', 'json', 'http', 'rejected', 'empty']) {
        for (const faults of [[fault], [fault, fault]]) {
            const f = load({ faults });
            await f.ready;
            assert.deepEqual(f.calls.slice(0, -3), ['quality', 'quality']);
            f.check(faults.length === 1 ? 'HIGH' : 'MEDIUM');
        }
    }

    const legacy = load({ faults: ['legacy'] });
    await legacy.ready;
    legacy.check('HIGH', 10); // No options. The normal start POST supplies FPS.
    const unavailable = load({ noFetch: true });
    await unavailable.ready;
    assert.deepEqual(unavailable.starts, [['MEDIUM', 10, false, false]]);
    assert.deepEqual(unavailable.players, []);

    for (const faults of [[], ['network']]) {
        const f = load({ hold: true, faults });
        await flush();
        assert.deepEqual(f.calls, ['quality']);
        assert.deepEqual(f.starts, []);
        f.select.value = 'SMOOTH';
        await f.stream.setQuality('SMOOTH');
        f.release();
        await f.ready;
        f.check('SMOOTH');
        assert.equal(f.calls.filter(r => r === 'quality').length, 1);
    }
}

const timeout = setTimeout(() => { throw new Error('Unsettled startup'); }, 10000);
test().then(() => console.log('Live quality startup checks passed'))
    .catch(error => { console.error(error); process.exitCode = 1; })
    .finally(() => clearTimeout(timeout));
