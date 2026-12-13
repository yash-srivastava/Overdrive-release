'use strict';

// Run with: node app/src/test/js/events_delete_front_harness.js
// Deleting only the dashcam front video warns when it runs into the next event,
// and the success toast names the front video, not a whole recording.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const src = fs.readFileSync(path.resolve(__dirname, '../../main/assets/web/shared/events.js'), 'utf8');

async function run({ front, overlap, laterOverlap = false, success = true }) {
    const seen = { dialog: null, toasts: [] };
    const sandbox = {
        window: {}, document: { getElementById: () => null }, console,
        fetch: async () => ({ json: async () => ({ success }) })
    };
    sandbox.window.BYD = {
        i18n: { t: (k) => k },
        utils: { confirmDialog: async (o) => { seen.dialog = o; return true; } },
        core: { toast: (msg, kind) => seen.toasts.push([msg, kind]) }
    };
    sandbox.BYD = sandbox.window.BYD;
    vm.createContext(sandbox);
    vm.runInContext(src, sandbox, { filename: 'events.js' });
    const ev = sandbox.window.BYD.events;
    const partner = { filename: 'front.mp4', overlapsNext: !!overlap };
    const partners = laterOverlap ? [partner, { filename: 'front2.mp4', overlapsNext: true }] : [partner];
    ev._activeRecording = { filename: 'cam.mp4', overlapsNext: partners.some(p => p.overlapsNext), partners };
    ev._srcFront = front;
    for (const fn of ['closeVideo', '_invalidatePlaceMemo', 'loadDatesWithRecordings', 'loadStorageStats', 'loadRecordings']) ev[fn] = async () => {};
    await ev.deleteVideoOnScreen();
    return seen;
}

(async () => {
    let s = await run({ front: true, overlap: true });
    assert.strictEqual(s.dialog.body, 'events.delete_front_only_body_overlap', 'front runs into the next event: warn');
    assert.deepStrictEqual(s.toasts, [['events.toast_front_deleted', 'success']]);

    s = await run({ front: true, overlap: false });
    assert.strictEqual(s.dialog.body, 'events.delete_front_only_body');
    assert.deepStrictEqual(s.toasts, [['events.toast_front_deleted', 'success']]);

    s = await run({ front: true, overlap: false, laterOverlap: true });
    assert.strictEqual(s.dialog.body, 'events.delete_front_only_body', 'only the first front video is deleted: no warning from a later one');

    s = await run({ front: false, overlap: true });
    assert.strictEqual(s.dialog.body, 'events.delete_360_only_body', '360 delete keeps its own text');
    assert.deepStrictEqual(s.toasts, [['events.toast_deleted', 'success']]);

    s = await run({ front: true, overlap: false, success: false });
    assert.deepStrictEqual(s.toasts, [['events.alert_delete_failed_generic', 'error']]);

    const en = JSON.parse(fs.readFileSync(path.resolve(__dirname, '../../main/assets/web/i18n/en.json'), 'utf8')).events;
    for (const k of ['delete_front_only_body_overlap', 'toast_front_deleted']) assert.ok(en[k], 'en.json has events.' + k);
    console.log('events_delete_front_harness: overlap warning and front toast passed');
})().catch((e) => { console.error(e); process.exit(1); });
