// Run with: node app/src/test/js/surveillance_localized_errors_harness.js
// The OEM dashcam card, the surveillance save toasts and the BYD Cloud merge switch show catalog text. Only an unmapped
// OEM start failure adds the daemon's own reason after the generic text, so it is not hidden.
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const shared = path.join(__dirname, '../../main/assets/web/shared');
const t = (key) => 'T[' + key + ']';

function oemCard(data) {
    const els = {};
    const el = () => ({ style: {}, textContent: '', classList: { toggle() {}, add() {}, remove() {} },
        setAttribute() {}, removeAttribute() {} });
    const toasts = [];
    const ctx = { window: {}, console: { warn() {} },
        document: { getElementById: (id) => els[id] || (els[id] = el()) } };
    ctx.window.BYD = ctx.BYD = { i18n: { t }, utils: { toast: (m) => toasts.push(m) } };
    vm.createContext(ctx);
    vm.runInContext(fs.readFileSync(path.join(shared, 'oem-dashcam-settings.js'), 'utf8'), ctx);
    ctx.BYD.oemDashcamSettings.renderStatus({}, 'continuous', data, 'hintC', 'hintS');
    return { status: els.oemPipelineStatus.textContent, toasts };
}

let passed = 0;
function test(name, fn) { return Promise.resolve(fn()).then(() => { passed++; console.log('PASS ' + name); }); }

(async () => {
    await test('panoramic camera id refusal maps to its catalog reason', () => {
        const r = oemCard({ lastStartError: 'OEM dashcam id 1 reports panoramic-strip dims; refusing',
            lastStartErrorCode: 'id_panoramic' });
        assert.strictEqual(r.status, 'T[oem_dashcam.start_error_prefix]T[oem_dashcam.start_error_id_panoramic]');
        assert.deepStrictEqual(r.toasts, [r.status]);
    });
    await test('other start failures show the generic catalog reason followed by the daemon reason', () => {
        const r = oemCard({ lastStartError: 'GL thread setup timed out', lastStartErrorCode: 'start_failed' });
        assert.strictEqual(r.status,
            'T[oem_dashcam.start_error_prefix]T[oem_dashcam.start_error_internal] (GL thread setup timed out)');
    });
    await test('disk writer aborts show the catalog disk reason', () => {
        const r = oemCard({ pipelineRunning: true, lastWriteError: 'rotation aborted (writerAbortedCorrupt latched)' });
        assert.strictEqual(r.status, 'T[oem_dashcam.write_error_prefix]T[oem_dashcam.write_error_disk]');
    });
    await test('a save with no reply rejects with the catalog car-unreachable text', async () => {
        const doc = { getElementById: () => null, querySelector: () => null, querySelectorAll: () => [],
            addEventListener() {}, readyState: 'loading', body: {} };
        const ctx = { document: doc, console: { warn() {}, log() {} }, setTimeout() {}, clearTimeout() {},
            window: { document: doc, addEventListener() {}, location: { search: '' } },
            localStorage: { getItem() { return null; }, setItem() {} },
            fetch: () => Promise.reject(new TypeError('Failed to fetch')), BYD: { i18n: { t } } };
        ctx.globalThis = ctx;
        vm.createContext(ctx);
        vm.runInContext(fs.readFileSync(path.join(shared, 'surveillance.js'), 'utf8'), ctx);
        await assert.rejects(ctx.BYD.surveillance._fetchJson('/api/surveillance/config', {}),
            (e) => e.message === 'T[offline.car_unreachable]');
    });
    await test('the BYD Cloud merge switch shows catalog text when the car gives no usable reply', async () => {
        const mergeStatus = async (reply) => {
            const els = {};
            const doc = { getElementById: (id) => els[id] || (els[id] = { style: {}, textContent: '' }),
                querySelector: () => null, querySelectorAll: () => [], addEventListener() {}, readyState: 'loading', body: {} };
            const ctx = { document: doc, console: { warn() {}, log() {} }, setTimeout() {}, clearTimeout() {},
                addEventListener() {}, location: { search: '' },
                localStorage: { getItem() { return null; }, setItem() {} }, fetch: reply, BYD: { i18n: { t } } };
            ctx.window = ctx.globalThis = ctx;
            vm.createContext(ctx);
            vm.runInContext(fs.readFileSync(path.join(shared, 'surveillance.js'), 'utf8'), ctx);
            ctx.BydCloud._mergeReady = true;
            await ctx.BydCloud.toggleCloudDataMerge(true);
            assert.strictEqual(els.bydCloudMergeToggle.checked, false);
            return els.bydCloudStatus.textContent;
        };
        assert.strictEqual(await mergeStatus(() => Promise.reject(new TypeError('Failed to fetch'))),
            '✗ T[offline.car_unreachable]');
        assert.strictEqual(await mergeStatus(() => Promise.resolve(
            { ok: false, status: 502, text: () => Promise.resolve('<html>Bad gateway</html>') })),
            '✗ T[byd_cloud.setting_save_failed]');
    });
    console.log(passed + '/5 localized surveillance error tests passed');
})().catch((e) => { console.error(e); process.exit(1); });
