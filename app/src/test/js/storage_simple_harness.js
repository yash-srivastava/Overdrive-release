'use strict';

// Run with: node app/src/test/js/storage_simple_harness.js
// The new interface's Storage choices can delete videos: they act on what the car holds, ask first, and show only what was saved.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const src = fs.readFileSync(path.join(__dirname, '../../main/assets/web/shared/storage.js'), 'utf8');
const page = fs.readFileSync(path.join(__dirname, '../../main/assets/web/local/storage.html'), 'utf8');
const G = 1e9;

function el() {
    const cls = {};
    const e = { cls, hidden: false, textContent: '', innerHTML: '', value: '', checked: false, disabled: false, style: {}, dataset: {}, parentNode: null,
        classList: { toggle(c, v) { cls[c] = !!v; }, add(c) { cls[c] = true; }, remove(c) { cls[c] = false; }, contains: c => !!cls[c] },
        querySelectorAll: () => [], querySelector: () => null, appendChild() {}, addEventListener() {}, setAttribute() {}, removeAttribute() {}, getAttribute: () => null, closest: () => e };
    return e;
}

/** `car` is what the car holds; `opts.answer` is the reply to every question. */
async function open(car, opts) {
    const o = Object.assign({ answer: true }, opts), els = {}, posts = [], toasts = [], asked = [], reads = [];
    const c = Object.assign({ rec: 'SD_CARD', surv: 'SD_CARD', recMb: 16000, survMb: 16000, sd: 127.8 * G, power: true, cleanup: true, off: false, hours: 24 }, car);
    const now = type => (type === 'SD_CARD' && !c.sd ? 'INTERNAL' : type);
    const settings = () => ({ success: true, recordingsStorageType: c.rec, surveillanceStorageType: c.surv, recordingsStorageTypeActive: now(c.rec), surveillanceStorageTypeActive: now(c.surv),
        recordingsLimitMb: c.recMb, surveillanceLimitMb: c.survMb, sdCardAvailable: !!c.sd, sdCardFreeSpace: c.sd / 2, sdCardTotalSpace: c.sd, usbAvailable: false,
        internalFreeSpace: 42 * G, internalTotalSpace: 110 * G, maxLimitMb: 104000, maxLimitMbSdCard: Math.floor(c.sd / 1048576), maxLimitMbUsb: 0 });
    const sandbox = {
        console: { log() {}, warn() {}, error: console.error }, Promise, setTimeout: () => 0, clearTimeout() {}, setInterval: () => 0, clearInterval() {}, location: {}, navigator: {}, addEventListener() {},
        document: { documentElement: { hasAttribute: () => !o.classic, getAttribute: () => (o.classic ? null : 'simple') }, visibilityState: 'visible', getElementById: id => (els[id] = els[id] || el()),
            querySelector: () => null, querySelectorAll: () => [], addEventListener() {}, createElement: el },
        fetch: async (url, req) => {
            reads.push(url);
            if (o.hold && !(req && req.method === 'POST')) await o.hold;
            if (o.fail && o.fail.test(url) && !(req && req.method === 'POST')) throw new TypeError('network error');
            const send = (body, ok = true) => ({ ok, status: ok ? 200 : 500, json: async () => body, text: async () => JSON.stringify(body) });
            if (req && req.method === 'POST') {
                const body = JSON.parse(req.body);
                posts.push(body);
                if (o.reject && posts.length >= o.reject) return send({ success: false, error: 'No room' });
                if (body.recordingsStorageType) c.rec = body.recordingsStorageType;
                if (body.surveillanceStorageType) c.surv = body.surveillanceStorageType;
                if ('recordingsLimitMb' in body) c.recMb = body.recordingsLimitMb;
                if ('surveillanceLimitMb' in body) c.survMb = body.surveillanceLimitMb;
                if ('enabled' in body) c.cleanup = body.enabled;
                return send(settings());
            }
            if (o.down) return send({ success: false }, false);
            if (url.startsWith('/api/settings/storage')) return send(settings());
            if (url.startsWith('/api/recordings/stats')) return send({ success: true, byType: {}, byVolume: { SD_CARD: { sentry: 15 * G, normal: 11 * G, oemDashcam: 3 * G } } });
            if (url.startsWith('/api/trips/storage')) return send({ success: true, storage: { storageType: 'INTERNAL', limitMb: 500 } });
            if (url.startsWith('/api/surveillance/config')) return send({ success: true, config: { enabled: true, operatingMode: 'onAndOff', keepUsbPowerOnAccOff: c.power } });
            if (url.startsWith('/api/storage/external')) {
                return send({ success: true, sdCardAvailable: !!c.sd, cleanupEnabled: c.cleanup, sdTurnsCleanupOn: !c.cleanup && !c.off, cdrUsage: 27 * G, reservedSpaceMb: 2000, protectedHours: c.hours, minFilesKeep: 10 });
            }
            return send({ success: false }, false);
        }
    };
    sandbox.window = sandbox;
    sandbox.BYD = { utils: { confirmDialog: async q => { asked.push(q); return o.answer; }, toast: m => toasts.push(m) }, core: { toast: m => toasts.push(m) },
        i18n: { t: (k, v) => k === 'recording.unit_gb' ? Object.values(v)[0] + ' GB' : k.replace('storage.simple_', '') + (v ? ' ' + Object.values(v).join(' ') : ''), onChange() {}, getLang: () => 'en' } };
    vm.runInNewContext(src, sandbox, { filename: 'storage.js' });
    const p = sandbox.BYD.storagePage;
    p._toast = m => toasts.push(m);
    await p.init();
    for (let i = 0; i < 20; i++) await new Promise(r => setImmediate(r));
    posts.length = toasts.length = 0;
    return { p, els, posts, toasts, asked, reads, c, o, sizes: () => [0, 1, 2].filter(i => !els['stSimpleSizeOpt' + i].hidden).map(i => els['stSimpleSizeName' + i].textContent + (els['stSimpleSize' + i].checked ? '*' : '')) };
}
const same = (a, b, m) => assert.deepStrictEqual(JSON.parse(JSON.stringify(a)), b, m);

async function main() {
    // Every control starts disabled, before the car has answered.
    ['stSimplePlaceCar', 'stSimplePlaceSd', 'stSimplePlaceUsb', 'stSimpleSize0', 'stSimpleSize2', 'stSimpleCamOn'].forEach(id => assert.match(page, new RegExp('id="' + id + '" disabled')));

    // Sizes follow the card in the slot, and Full is always there for a card.
    for (const [bytes, want] of [[63.8, ['16 GB', '32 GB*', 'full']], [127.8, ['32 GB*', '64 GB', 'full']], [255.8, ['64 GB', '128 GB', 'full']], [511.6, ['128 GB', '256 GB', 'full']], [1000.2, ['250 GB', '500 GB', 'full']], [2000.1, ['500 GB', '1000 GB', 'full']]]) {
        same((await open({ sd: bytes * G })).sizes(), want, bytes + ' GB');
    }
    same((await open({ recMb: 0, survMb: 0 })).sizes(), ['32 GB', '64 GB', 'full*']);
    same((await open({ rec: 'INTERNAL', surv: 'INTERNAL', recMb: 500, survMb: 500 })).sizes(), ['14 GB', '28 GB'], 'no Full to pick in the car');
    assert.ok((await open({ surv: 'INTERNAL' })).els.stSimpleSize.hidden, 'two places: no single size');

    // Nothing read, nothing written.
    let t = await open({}, { down: true });
    await t.p.simplePlace('INTERNAL');
    await t.p.simpleSize(0);
    same(t.posts, []);
    assert.ok(t.els.stSimpleRows.hidden);
    assert.strictEqual(t.els.stSimpleTitle.textContent, 'unreachable');

    // More space, up to Full: one write, no question.
    t = await open();
    await t.p.simpleSize(2);
    same([t.posts, t.asked.length], [[{ recordingsLimitMb: 0, surveillanceLimitMb: 0 }], 0]);
    same(t.sizes(), ['32 GB', '64 GB', 'full*']);

    // Less space deletes videos: asked first, Cancel sends nothing and the choice goes back.
    t = await open({ recMb: 0, survMb: 0 }, { answer: false });
    await t.p.simpleSize(0);
    same([t.posts, t.asked.length, t.asked[0].danger], [[], 1, true]);
    same(t.sizes(), ['32 GB', '64 GB', 'full*']);

    // Another card since the page was drawn: the tapped size is not one of its own.
    t = await open();
    t.c.sd = 63.8 * G;
    await t.p.simpleSize(1);
    same(t.posts, []);

    // To the card: one write for both, and the dashcam deletion it starts is announced.
    t = await open({ rec: 'INTERNAL', surv: 'INTERNAL', recMb: 500, survMb: 500, cleanup: false });
    await t.p.simplePlace('SD_CARD');
    same(t.posts, [{ recordingsStorageType: 'SD_CARD', surveillanceStorageType: 'SD_CARD' }]);
    assert.ok(t.asked[0].body.includes('ask_cam') && t.asked[0].danger);
    t = await open({ rec: 'INTERNAL', surv: 'INTERNAL', cleanup: false, off: true });
    await t.p.simplePlace('SD_CARD');
    assert.ok(!t.asked[0].body.includes('ask_cam'), 'turned off by the user: stays off');

    // Sentry can't use the card without USB power: it isn't sent there, and the dialog says so.
    t = await open({ rec: 'INTERNAL', surv: 'INTERNAL', power: false });
    await t.p.simplePlace('SD_CARD');
    same(t.posts, [{ recordingsStorageType: 'SD_CARD' }]);
    assert.ok(t.asked[0].body.includes('ask_sentry_stays'));

    // Refused (or the PIN cancelled): nothing changed, and it says why.
    t = await open({ rec: 'INTERNAL', surv: 'INTERNAL' }, { reject: 1 });
    await t.p.simplePlace('SD_CARD');
    assert.strictEqual(t.posts.length, 1);
    assert.ok(t.toasts.some(m => String(m).includes('No room')), String(t.toasts));
    assert.ok(t.els.stSimplePlaceCar.checked && !t.els.stSimplePlaceSd.checked);

    // Two places: neither is picked.
    t = await open({ surv: 'INTERNAL' });
    assert.strictEqual(t.els.stSimpleTitle.textContent, 'two_places');
    assert.ok(!t.els.stSimplePlaceSd.checked && !t.els.stSimplePlaceCar.checked);

    // The card is gone at the tap: no question, no write.
    t = await open({ rec: 'INTERNAL', surv: 'INTERNAL' });
    t.c.sd = 0;
    await t.p.simplePlace('SD_CARD');
    same([t.posts, t.asked.length], [[], 0]);

    // Unsaved edits in the advanced cards are never sent along or lost.
    t = await open();
    t.p.config.recordingsLimitMb = 9000;
    await t.p.simpleSize(2);
    same(t.posts, []);
    assert.strictEqual(t.p.config.recordingsLimitMb, 9000);
    same(t.toasts, ['apply_first']);

    // A place that holds less: the lower limit is in the same write, so the car asks for its own confirmation. No Limit stays.
    t = await open({ sd: 1000.2 * G, recMb: 250000, survMb: 0 });
    await t.p.simplePlace('INTERNAL');
    same(t.posts, [{ recordingsStorageType: 'INTERNAL', recordingsLimitMb: 104000, surveillanceStorageType: 'INTERNAL' }]);
    assert.ok(t.asked[0].body.includes('ask_less_room') && t.asked[0].body.includes('ask_fills_car') && t.asked[0].danger);

    // Together the two limits don't fit in the car, though each one does.
    t = await open({ sd: 255.8 * G, recMb: 64000, survMb: 64000 }, { answer: false });
    await t.p.simplePlace('INTERNAL');
    assert.ok(t.asked[0].body.includes('ask_fills_car') && !t.asked[0].body.includes('ask_less_room'));
    t = await open({ recMb: 500, survMb: 500 }, { answer: false });
    await t.p.simplePlace('INTERNAL');
    assert.ok(!t.asked[0].body.includes('ask_fills_car'));

    // A smaller card than before: the two lowered limits never read as more than the card.
    t = await open({ recMb: 121623, survMb: 121623 });
    assert.ok(t.els.stSimpleSizeText.textContent.includes('size_now 127.8 GB'), t.els.stSimpleSizeText.textContent);

    // Saved, then the read after it fails: the page shows what the car's reply said.
    t = await open();
    const post = t.p._postStorageSection;
    t.p._postStorageSection = async function () { const data = await post.apply(this, arguments); t.o.fail = /settings\/storage/; return data; };
    await t.p.simplePlace('INTERNAL');
    assert.strictEqual(t.els.stSimpleTitle.textContent, 'new_car');

    // Apply and the sliders wait while a Simple write reads the car again.
    t = await open();
    let release;
    t.o.hold = new Promise(r => { release = r; });
    const write = t.p.simpleSize(2);
    t.p.config.recordingsLimitMb = 9000;
    assert.strictEqual(t.p._editable('settings'), false);
    await t.p._applyNow();
    same(t.posts, []);
    t.p.config.recordingsLimitMb = 16000;
    release();
    await write;
    same(t.posts, [{ recordingsLimitMb: 0, surveillanceLimitMb: 0 }]);

    // A card being formatted takes no change.
    t = await open();
    t.p._sdFormatPolling = true;
    await t.p.simpleSize(2);
    same([t.posts, t.els.stSimpleTitle.textContent], [[], 'formatting']);

    // Sentry's power setting unknown: no claim about where it saves, and it's read again on each tick.
    t = await open({}, { fail: /surveillance\/config/ });
    assert.strictEqual(t.els.stSimpleTitle.textContent, 'checking');
    t.o.fail = null;
    t.p._tick();
    for (let i = 0; i < 20; i++) await new Promise(r => setImmediate(r));
    assert.strictEqual(t.els.stSimpleTitle.textContent, 'new_sd');

    // State lines: no card, and a parked Sentry without power.
    assert.strictEqual((await open({ sd: 0 })).els.stSimpleTitle.textContent, 'missing_sd');
    assert.strictEqual((await open({ power: false })).els.stSimpleTitle.textContent, 'parked');

    // Classic interface: no extra read, no sizes per place.
    t = await open({}, { classic: true });
    t.reads.length = 0;
    t.p._tick();
    assert.ok(!t.reads.some(u => /volumes=1|surveillance\/config/.test(u)), String(t.reads));

    // The dashcam question uses the car's values of now, and the switch saves only after a yes.
    t = await open({ cleanup: false, off: true });
    t.c.hours = 48;
    await t.p.simpleCam(true);
    assert.ok(t.asked[0].body.includes('cam_ask_kept 48'), t.asked[0].body);
    same([t.posts, t.els.stSimpleCamOn.checked], [[{ enabled: true }], true]);
    t = await open({ cleanup: false, off: true });
    let answer;
    t.o.hold = new Promise(r => { answer = r; });
    const first = t.p.simpleCam(true);
    assert.ok(t.els.stSimpleCamOn.disabled, 'no second question while it reads');
    await t.p.simpleCam(true);
    t.o.answer = false;
    answer();
    await first;
    same([t.posts, t.asked.length, t.els.stSimpleCamOn.disabled], [[], 1, false]);
    t.asked.length = 0;
    t.o.fail = /storage\/external/;
    await t.p.simpleCam(true);
    same([t.posts, t.asked.length, t.els.stSimpleCamOn.checked], [[], 0, false]);

    // The bar adds up to the card; the dashcam switch asks before it deletes.
    t = await open({ cleanup: false, off: true }, { answer: false });
    assert.ok(!t.els.stSimpleMap.hidden);
    assert.strictEqual(t.els.stMapSizeRec.textContent, t.p.formatSize(14 * G));
    await t.p.simpleCam(true);
    same([t.posts, t.asked.length, t.els.stSimpleCamOn.checked], [[], 1, false]);
    // The card is swapped, or another browser changes a limit, while the question stands: the answer no longer counts.
    for (const change of [c => { c.sd = 31.9 * G; }, c => { c.recMb = 50000; }]) {
        t = await open({ rec: 'INTERNAL', surv: 'INTERNAL' });
        const now = t;
        Object.defineProperty(t.o, 'answer', { get() { change(now.c); return true; } });
        await t.p.simplePlace('SD_CARD');
        same([t.posts, t.asked.length, t.toasts], [[], 1, ['pick_again']]);
    }

    // A lower limit from the advanced cards, which may be hidden by now: Apply asks too, and No undoes it there.
    for (const [opts, posts, asked] of [[{ answer: false }, [], 1], [{ answer: true }, [5000], 1], [{ classic: true }, [5000], 0]]) {
        t = await open({}, opts);
        t.p.updateRecLimit('5000');
        await t.p.applySettings();
        same([t.posts.map(b => b.recordingsLimitMb), t.asked.length, t.p._anyDirty()], [posts, asked, false]);
    }

    console.log('storage_simple_harness: sizes, places, questions and refusals passed');
}
main().catch(e => { console.error(e); process.exit(1); });
