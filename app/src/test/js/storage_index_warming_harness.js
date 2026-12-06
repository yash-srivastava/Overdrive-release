'use strict';

// Run with: node app/src/test/js/storage_index_warming_harness.js
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const src = fs.readFileSync(path.resolve(__dirname,
    '../../main/assets/web/shared/storage.js'), 'utf8');

function setup(fetch) {
    const timers = new Map();
    let nextId = 1;
    let statsReads = 0;
    const sandbox = {
        window: {},
        fetch,
        console,
        document: { getElementById: () => null },
        setTimeout(fn, delay) {
            const id = nextId++;
            timers.set(id, { fn, delay });
            return id;
        },
        clearTimeout(id) { timers.delete(id); }
    };
    sandbox.window.BYD = {};
    sandbox.BYD = sandbox.window.BYD;
    vm.createContext(sandbox);
    vm.runInContext(src, sandbox, { filename: 'storage.js' });
    const page = sandbox.BYD.storagePage;
    page.loadStorageSettings = () => {};
    page.loadTripStorage = () => {};
    page.loadStorageStats = () => { statsReads++; };
    page._cdrVisible = () => false;
    return { page, timers, reads: () => statsReads };
}

const warming = { success: true, indexState: { warming: true, done: 1, total: 5 } };
const unavailable = { indexUnavailable: true };
const ready = { success: true };

// Warmup retry must not bypass the regular index-down polling policy.
{
    const { page, timers, reads } = setup();
    page._applyStats(warming);
    assert.strictEqual(timers.size, 1);
    page._applyStats(unavailable);
    assert.strictEqual(timers.size, 0, 'obsolete warmup timer must be cancelled');
    assert.strictEqual(page._warmingPollTimer, null);
    assert.strictEqual(page._warmingPollAttempt, 0);
    assert.strictEqual(page.stats, null);
    assert.strictEqual(page._indexDown, true);
    page._tick();
    page._tick();
    assert.strictEqual(reads(), 0);
    page._tick();
    assert.strictEqual(reads(), 1);
}

// Recovery into another warmup restarts at the initial delay.
{
    const { page, timers } = setup();
    page._applyStats(warming);
    page._applyStats(warming);
    assert.deepStrictEqual([...timers.values()].map(t => t.delay), [4000]);
    page._applyStats(unavailable);
    page._applyStats(unavailable);
    page._applyStats(warming);
    assert.strictEqual(page._indexDown, false);
    assert.deepStrictEqual([...timers.values()].map(t => t.delay), [2000]);
}

// Healthy warmup still backs off and stops when the index is ready.
{
    const { page, timers, reads } = setup();
    for (const delay of [2000, 4000, 8000, 10000, 10000]) {
        page._applyStats(warming);
        assert.deepStrictEqual([...timers.values()].map(t => t.delay), [delay]);
    }
    const id = page._warmingPollTimer;
    const timer = timers.get(id);
    timers.delete(id);
    timer.fn();
    assert.strictEqual(reads(), 1);
    assert.strictEqual(page._warmingPollTimer, null);
    page._applyStats(warming);
    page._applyStats(ready);
    assert.strictEqual(timers.size, 0);
    assert.strictEqual(page._warmingPollAttempt, 0);
    assert.strictEqual(page._indexDown, false);
}

// A generic failed response is not evidence that the index recovered.
{
    const { page, timers, reads } = setup();
    page._applyStats(unavailable);
    assert.strictEqual(page._applyStats({ success: false }), false);
    assert.strictEqual(page._indexDown, true);
    assert.strictEqual(page.stats, null);
    assert.strictEqual(timers.size, 0);
    page._tick();
    page._tick();
    assert.strictEqual(reads(), 0);
    page._tick();
    assert.strictEqual(reads(), 1);
    page._applyStats(ready);
    assert.strictEqual(page._indexDown, false);
    page._tick();
    assert.strictEqual(reads(), 2);
}

// The shared edit path must preserve the surveillance-only parked-power gate,
// the per-category ceiling and the different usage repaint paths.
{
    const { page } = setup();
    const calls = [];
    for (const name of ['renderSurveillance', 'renderRecordings', 'renderTrips',
        'renderUsage', 'renderTripUsage', 'updateCdrVisibility', 'markChanged']) {
        page[name] = () => calls.push(name);
    }
    page._toast = (message, level) => calls.push(level);
    page._hydrated = true;
    page._loaded = { settings: true, trips: true };
    page.volumes.sdCardAvailable = true;
    page.volumes.maxLimitMbSdCard = 300;
    page.tripMeta = { maxLimitMbSdCard: 200 };
    page.keepUsbPowerOnAccOff = false;
    page.setSurvStorageType('SD_CARD');
    assert.strictEqual(page.config.surveillanceStorageType, 'INTERNAL');
    assert.deepStrictEqual(calls.splice(0), ['warning']);
    page.setRecStorageType('SD_CARD');
    assert.strictEqual(page.config.recordingsLimitMb, 300);
    assert.deepStrictEqual(calls.splice(0), ['renderRecordings', 'renderUsage',
        'updateCdrVisibility', 'markChanged']);
    page.setTripStorageType('SD_CARD');
    assert.strictEqual(page.config.tripsLimitMb, 200);
    assert.deepStrictEqual(calls.splice(0), ['renderTrips', 'updateCdrVisibility', 'markChanged']);
    page.setTripStorageType('USB');
    assert.strictEqual(page.config.tripsStorageType, 'SD_CARD');
    assert.deepStrictEqual(calls.splice(0), ['error']);
    page.keepUsbPowerOnAccOff = true;
    page.setSurvStorageType('SD_CARD');
    assert.strictEqual(page.config.surveillanceLimitMb, 300);
    page.setNoLimit('surveillance', true);
    assert.strictEqual(page.config.surveillanceLimitMb, 0);
    page.setNoLimit('surveillance', false);
    assert.strictEqual(page.config.surveillanceLimitMb, 300);
    page._loaded.trips = false;
    page.updateTripLimit('123');
    assert.strictEqual(page.config.tripsLimitMb, 200);
    page.updateRecLimit('invalid');
    assert.strictEqual(page.config.recordingsLimitMb, 300);
    page.updateRecLimit('250');
    assert.strictEqual(page.config.recordingsLimitMb, 250);
}

// Numeric zero is a real DVR setting; omitted/non-numeric fields retain their values.
{
    const { page } = setup();
    page._adoptCdrLimits({ protectedHours: 0, minFilesKeep: 0, reservedSpaceMb: '100' });
    assert.strictEqual(page.cdrConfig.protectedHours, 0);
    assert.strictEqual(page.cdrConfig.minFilesKeep, 0);
    assert.strictEqual(page.cdrConfig.reservedSpaceMb, 2000);
    let saves = 0;
    page.saveCdrConfig = () => { saves++; };
    page.updateCdrMinKeep('5');
    assert.strictEqual(saves, 0);
    page._hydrated = true;
    page._cdrReady = true;
    page.updateCdrMinKeep('5');
    page.updateCdrProtected('0');
    assert.strictEqual(saves, 2);
    assert.strictEqual(page._cdrWriteVersion, 2);
    assert.strictEqual(page._cdrDirty.minFilesKeep, 5);
    assert.strictEqual(page._cdrDirty.protectedHours, 0);
}

// The common HTTP validation must not merge the two request/response schemas.
async function checkStorageWrites() {
    const requests = [];
    let reply = { success: true, recordingsLimitMb: 250 };
    let ok = true;
    const { page } = setup(async (url, options) => {
        requests.push([url, JSON.parse(options.body)]);
        return { ok, status: ok ? 200 : 409, json: async () => reply };
    });
    page._commit('recordings');
    page._commit('trips');
    page.config.recordingsLimitMb = 300;
    await page._commitSettingsSection('recordings');
    assert.strictEqual(page.saved.recordingsLimitMb, 250);
    assert.deepStrictEqual(requests.shift(), ['/api/settings/storage', { recordingsLimitMb: 300 }]);

    page.config.tripsLimitMb = 400;
    reply = { success: true, appliedLimitMb: 350, rejected: [{ field: 'storageLimitMb' }] };
    const rejected = await page._commitTrips();
    assert.strictEqual(rejected[0].field, 'storageLimitMb');
    assert.strictEqual(page.saved.tripsLimitMb, 350);
    assert.deepStrictEqual(requests.shift(), ['/api/trips/storage', { storageLimitMb: 400 }]);

    page.config.tripsLimitMb = 450;
    ok = false;
    reply = { success: false, error: 'rejected' };
    await assert.rejects(page._commitTrips(), /rejected/);
    assert.strictEqual(page.config.tripsLimitMb, 350);
}

checkStorageWrites().then(() => {
    console.log('storage_index_warming_harness: polling, edits, DVR and write scenarios passed');
}).catch(error => {
    console.error(error);
    process.exitCode = 1;
});
