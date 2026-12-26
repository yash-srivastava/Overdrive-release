'use strict';

// Run with: node app/src/test/js/safekeep_simple_harness.js
// The new interface's SafeKeep switches write whole arrays: no tap may lose a rule, an option or an unsaved edit.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const web = path.join(__dirname, '../../main/assets/web');
const source = fs.readFileSync(path.join(web, 'shared/safekeep.js'), 'utf8');
const common = fs.readFileSync(path.join(web, 'shared/safekeep-common.js'), 'utf8');
const page = fs.readFileSync(path.join(web, 'local/safekeep.html'), 'utf8');
const copy = o => JSON.parse(JSON.stringify(o));
const settle = async () => { for (let i = 0; i < 30; i++) await new Promise(r => setImmediate(r)); };

function el() {
    const cls = {};
    return { cls, hidden: false, textContent: '', innerHTML: '', value: '', checked: false, disabled: false, style: {},
        classList: { toggle(c, v) { cls[c] = !!v; }, add(c) { cls[c] = true; }, remove(...c) { c.forEach(x => { cls[x] = false; }); }, contains: c => !!cls[c] },
        querySelectorAll: () => [], appendChild() {}, addEventListener() {}, setAttribute() {}, getAttribute: () => null };
}
const dest = (id, o) => Object.assign({ id, type: 'webdav', name: id, enabled: true, params: {} }, o);
const rule = (lane, ids, o) => Object.assign({ lane, dest: ids, rule: { preset: 'wifi_any' } }, o);

function open(config, how, dests) {
    const els = {}, posts = [], toasts = [], timers = [];
    const car = { config: Object.assign({ limits: { mobileCapMb: 500, homeSsids: ['Home'] }, webhooks: [] }, config), on: true };
    const sandbox = {
        console, Promise, Event: function () {}, setTimeout: f => timers.push(f), clearTimeout() {}, location: { hash: '' }, navigator: {},
        addEventListener() {},
        document: {
            hidden: false, documentElement: { getAttribute: () => 'simple' }, body: el(),
            // Lane fields exist only once their card is drawn; without them the page keeps the rule as it is.
            getElementById: id => /^sk(Inc_|SnapMobile|Backfill_|C[A-Z])/.test(id) ? null : (els[id] = els[id] || el()),
            querySelector: () => null, querySelectorAll: () => [], addEventListener() {}, createElement: el
        },
        BYD: { core: { toast: m => toasts.push(m) }, units: { num: String, size: (n, u) => n + ' ' + u },
            i18n: { t: k => k, plural: k => k, getLang: () => 'en', onChange() {} } },
        fetch: async (url, opts) => {
            const send = (o, ok = true) => ({ ok, status: ok ? 200 : 500, text: async () => JSON.stringify(o) });
            if (opts.method === 'POST') {
                const body = JSON.parse(opts.body);
                posts.push({ url, body });
                if (url.endsWith('/config')) Object.assign(car.config, copy(body));
                return send({ success: true });
            }
            if (how === 'hold') await new Promise(() => {});
            if (how === 'fail') return send({ success: false, error: 'x' }, false);
            return send(url.endsWith('/config') ? { config: copy(car.config) } : { enabled: car.on, state: 'idle', backlog: {}, destinations: dests || [] });
        }
    };
    sandbox.window = sandbox;
    vm.runInNewContext(common, sandbox);
    vm.runInNewContext(source, sandbox);
    sandbox.SK.init();
    return { SK: sandbox.SK, els, posts, toasts, car, poll: () => timers.pop()() };
}

async function main() {
    // The rows start hidden by a class (app-tabs clears [hidden]) and every switch starts disabled.
    assert.match(page, /<section class="card sk-hidden" id="skSimpleRows">/);
    ['skSimpleOn', 'skSimpleMobile', 'skSimpleDashcam'].forEach(id => assert.match(page, new RegExp('id="' + id + '" disabled')));

    const three = () => [rule('evidence', ['a']), rule('trips', ['a']), rule('settings', ['a'])];

    // A tap before the config is there, or after it failed to load, writes nothing.
    for (const how of ['hold', 'fail']) {
        const f = open({ destinations: [dest('a')], routes: three() }, how);
        f.SK._simpleMobile(true);
        f.SK._simpleDashcam(true);
        f.SK.saveLimits();
        await settle();
        assert.deepStrictEqual(f.posts, [], how);
        assert.ok(f.els.skSimpleMobile.disabled && f.els.skSimpleDashcam.disabled && f.els.skSimpleOn.disabled, how);
        assert.ok(f.els.skSimpleRows.cls['sk-hidden'], how);
    }

    // Unsaved Limits edits survive a tap; unsaved lane edits stop it.
    let f = open({ destinations: [dest('a')], routes: three() });
    await settle();
    f.els.skMobileCap.value = '2000';
    f.els.skSsidInput = Object.assign(el(), { value: 'Garage' });
    f.SK.addSsid();
    f.SK._simpleMobile(true);
    await settle();
    assert.deepStrictEqual(f.car.config.routes.map(r => r.rule.preset), ['wifi_or_mobile', 'wifi_or_mobile', 'wifi_or_mobile']);
    assert.strictEqual(f.els.skMobileCap.value, '2000');
    assert.match(f.els.skHomeSsids.innerHTML, /Garage/);
    f.SK.saveLimits();
    await settle();
    assert.deepStrictEqual(f.car.config.limits.homeSsids, ['Home', 'Garage']);
    // A storage chip tapped off and on again is not an edit; a tap keeps rules changed from another device.
    f.car.config.routes[0].includeProximity = false;
    f.SK._laneDest('trips', 'a');
    f.SK._laneDest('trips', 'a');
    f.SK._simpleMobile(false);
    await settle();
    assert.deepStrictEqual(f.car.config.routes.map(r => [r.rule.preset, r.includeProximity]), [['wifi_any', false], ['wifi_any', undefined], ['wifi_any', undefined]]);
    f.SK._laneToggle('trips', false);
    const before = f.posts.length;
    f.SK._simpleMobile(false);
    await settle();
    assert.strictEqual(f.posts.length, before);
    assert.ok(f.toasts.includes('safekeep.simple_save_lanes_first') || f.toasts.some(m => /What to copy/.test(m)));

    // After a storage was removed, the fix button points the old rules at the new one and keeps every option.
    const old = [rule('evidence', [], { includeProximity: false, rule: { preset: 'wifi_any', network: { mobile: 'snapshots' } } }),
        rule('archive', [], { includeOemDashcam: false, rule: { preset: 'home_night' } }), rule('tripExports', [])];
    f = open({ destinations: [dest('b')], routes: copy(old) });
    await settle();
    f.SK._simpleFix();
    await settle();
    assert.deepStrictEqual(f.car.config.routes.slice(0, 3), old.map(r => Object.assign({}, r, { dest: ['b'] })));
    assert.deepStrictEqual(f.car.config.routes.slice(3).map(r => r.lane), ['trips']);
    assert.match(f.els.skSimpleMobileValue.textContent, /snapshots/i);

    // With another rule still live, only the ones left without a storage are pointed again; none is added.
    let g = open({ destinations: [dest('b'), dest('c', { enabled: false })], routes: [rule('evidence', []), rule('archive', ['c', 'b'])] });
    await settle();
    assert.strictEqual(g.els.skSimpleFix.hidden, false);
    g.SK._simpleFix();
    await settle();
    assert.deepStrictEqual(g.car.config.routes.map(r => [r.lane, r.dest]), [['evidence', ['b']], ['archive', ['c', 'b']]]);

    // A NAS the driver turned off is not picked for the dashcam while the cloud account is in use.
    g = open({ destinations: [dest('d', { type: 'gdrive' }), dest('nas', { enabled: false })], routes: [rule('evidence', ['d'])] });
    await settle();
    g.SK._simpleDashcam(true);
    await settle();
    assert.deepStrictEqual(g.car.config.routes[1].dest, ['d']);

    // A full storage nothing is sent to is not a fault either, and is not named.
    g = open({ destinations: [dest('d'), dest('nas')], routes: [rule('evidence', ['d'])] }, null, [{ id: 'nas', state: 'quota_full' }]);
    await settle();
    assert.ok(g.els.skSimpleFix.hidden);
    assert.strictEqual(g.els.skSimpleDest.textContent, 'd');

    // Turned off from another device: off, not "could not start".
    g.car.on = g.car.config.enabled = false;
    g.poll();
    await settle();
    assert.ok(g.els.skSimpleFix.hidden && !g.els.skSimpleOn.checked);

    // Dashcam off then on brings its rule back as it was.
    const dashcam = copy(f.car.config.routes.find(r => r.lane === 'archive'));
    f.SK._simpleDashcam(false);
    await settle();
    assert.ok(!f.car.config.routes.some(r => r.lane === 'archive'));
    f.SK._simpleDashcam(true);
    await settle();
    assert.deepStrictEqual(f.car.config.routes.find(r => r.lane === 'archive'), dashcam);

    // A turned-off storage is a fault only when something is sent nowhere else.
    for (const [ids, fault] of [[['a', 'b'], false], [['b'], true]]) {
        f = open({ destinations: [dest('a'), dest('b', { enabled: false })], routes: [rule('evidence', ids), rule('trips', ['a'])] });
        await settle();
        assert.strictEqual(f.els.skSimpleFix.hidden, !fault, String(ids));
        assert.strictEqual(f.els.skDash.cls['is-fault'], fault, String(ids));
        assert.strictEqual(f.els.skSimpleDest.textContent, 'a');
    }
    console.log('safekeep simple harness: ok');
}

main().catch(e => { console.error(e); process.exit(1); });
