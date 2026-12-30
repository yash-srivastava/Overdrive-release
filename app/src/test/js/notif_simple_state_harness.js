'use strict';

// Run with node app/src/test/js/notif_simple_state_harness.js.
// Checks the Simple "Alerts" card of notifications.html: what the car says, and the phone switch.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const web = path.join(__dirname, '../../main/assets/web');
const page = fs.readFileSync(path.join(web, 'local/notifications.html'), 'utf8');
const en = JSON.parse(fs.readFileSync(path.join(web, 'i18n/en.json'), 'utf8')).notif;
const start = page.indexOf('window.NxSimple = (function () {');
const end = page.indexOf('\n        })();\n', start);
assert.ok(start > 0 && end > start, 'NxSimple block found');
const source = page.slice(start, end) + '\n        })();';

function el() {
    return { hidden: false, textContent: '', checked: false, disabled: false,
        classList: { on: {}, toggle(c, v) { this.on[c] = !!v; } } };
}

function fixture(opts) {
    const ids = ['nxDash', 'nxTitle', 'nxState', 'nxSwitch', 'nxOn', 'nxNote', 'nxWhen', 'nxTest', 'nxTgValue', 'nxSevNote'];
    const els = {};
    ids.forEach(id => { els[id] = el(); });
    const radios = ['info', 'warn'].map(value => ({ value, checked: false }));
    const sandbox = {
        ORIGIN_OK: opts.origin !== false,
        Notification: { permission: opts.permission || 'default' },
        state: { currentSubscriptionId: opts.subId || null, minSeverity: opts.sev || 'info' },
        isPwaInstalled: () => true,
        getPushSubscription: async () => ({ sub: opts.subscribed ? {} : null }),
        // Like the page: a successful enable leaves the server id in state, a disable clears it.
        enablePush: () => new Promise(resolve => { opts.finish = () => { sandbox.state.currentSubscriptionId = opts.subscribed ? 'a' : null; resolve(); }; }),
        disablePush: () => new Promise(resolve => { opts.finish = () => { sandbox.state.currentSubscriptionId = null; resolve(); }; }),
        localStorage: { getItem: () => null, setItem() {} },
        // Like core.js: plural() reads only the active catalog (here: none, as in a language without
        // these keys) and returns the key; t() falls back to English and reads nested one/other paths.
        BYD: { i18n: {
            t: (k, vars) => k.replace('notif.', '').split('.').reduce((o, p) => o && o[p], en).replace('{count}', vars && vars.count),
            plural: k => k
        } },
        document: {
            documentElement: {
                getAttribute: () => 'simple',
                classList: { contains: c => c === 'is-app-webview' && !!opts.car }
            },
            getElementById: id => els[id] || null,
            getElementsByName: () => radios,
            querySelectorAll: () => [],
            addEventListener() {}
        },
        addEventListener() {},
        setTimeout() {},
        location: { hash: '' }
    };
    sandbox.window = sandbox;
    vm.runInNewContext(source, sandbox);
    return { nx: sandbox.NxSimple, els, radios };
}

const settle = () => new Promise(resolve => setImmediate(resolve));
const TG = { unset: { configured: false, paired: false }, wait: { configured: true, paired: false }, ok: { configured: true, paired: true } };

async function main() {
    // Car: one line about where alerts go; the note only when nothing is set up.
    // phones undefined = the subscriptions call failed or was skipped: the count is unknown.
    for (const [tg, phones, line, none] of [
        [TG.unset, undefined, en.simple_state_unknown, false],
        [TG.ok, undefined, en.simple_to_tg, false],
        [TG.unset, 0, en.simple_state_none, true],
        [TG.wait, 0, en.simple_state_none, true],
        [null, 0, en.simple_state_unknown, false],
        [TG.unset, 1, 'Alerts go to 1 phone.', false],
        [null, 3, 'Alerts go to 3 phones.', false],
        [TG.ok, 0, en.simple_to_tg, false],
        [TG.ok, 1, 'Alerts go to 1 phone and Telegram.', false],
        [TG.ok, 2, 'Alerts go to 2 phones and Telegram.', false]
    ]) {
        const f = fixture({ car: true });
        f.nx.telegram(tg);
        assert.strictEqual(f.els.nxState.textContent, '', 'no line until subscriptions are known');
        if (phones !== undefined) f.nx.phones(phones);
        f.nx.ready();
        await settle();
        const name = JSON.stringify([tg, phones]);
        assert.strictEqual(f.els.nxDash.classList.on['is-on'], !!(phones || (tg && tg.paired)), 'chip lit ' + name);
        assert.strictEqual(f.els.nxState.textContent, line, name);
        assert.strictEqual(f.els.nxSwitch.hidden, true, 'no switch in the car ' + name);
        assert.strictEqual(f.els.nxNote.hidden, !none, 'note ' + name);
        assert.strictEqual(f.els.nxWhen.hidden && f.els.nxTest.hidden, true, name);
        assert.strictEqual(f.els.nxTgValue.textContent, tg ? en['simple_tg_' + (tg.paired ? 'ok' : tg.configured ? 'pending' : 'unset')] : '');
    }

    // Phone: on only when the server knows this phone. A browser subscription whose registration
    // failed (no server id) reads off, so the switch can turn it on again.
    for (const [opts, line, checked, disabled, live] of [
        [{ subscribed: true, subId: 'a', sev: 'warn' }, en.simple_phone_on, true, false, true],
        [{ subscribed: true }, en.simple_phone_off, false, false, false],
        [{}, en.simple_phone_off, false, false, false],
        [{ permission: 'denied' }, en.simple_phone_blocked, false, true, false],
        [{ origin: false }, en.simple_phone_secure, false, true, false]
    ]) {
        const f = fixture(opts);
        f.nx.telegram(TG.unset);
        f.nx.ready();
        await settle();
        const name = JSON.stringify(opts);
        assert.strictEqual(f.els.nxTitle.textContent, en.simple_phone_title);
        assert.strictEqual(f.els.nxState.textContent, line, name);
        assert.strictEqual(f.els.nxSwitch.hidden, false, name);
        assert.strictEqual(f.els.nxOn.checked, checked, name);
        assert.strictEqual(f.els.nxOn.disabled, disabled, name);
        assert.strictEqual(f.els.nxWhen.hidden, !live, name);
        assert.strictEqual(f.els.nxTest.hidden, !live, name);
        assert.strictEqual(f.els.nxDash.classList.on['is-on'], checked, 'chip lit ' + name);
        if (live) assert.deepStrictEqual(f.radios.map(r => r.checked), [false, true], 'Important only checked');
    }

    // The switch says what it is doing, then shows the new state; a second tap while busy is ignored.
    for (const [on, busyText] of [[false, en.simple_phone_busy_off], [true, en.simple_phone_busy]]) {
        const opts = { subscribed: !on, subId: on ? null : 'a' };
        const f = fixture(opts);
        f.nx.ready();
        await settle();
        const done = f.nx.toggle(on);
        assert.strictEqual(f.els.nxState.textContent, busyText);
        assert.strictEqual(f.els.nxOn.disabled, true, 'locked while busy');
        f.nx.toggle(!on);
        opts.subscribed = on;
        opts.finish();
        await done;
        assert.strictEqual(f.els.nxState.textContent, on ? en.simple_phone_on : en.simple_phone_off);
        assert.strictEqual(f.els.nxOn.checked, on);
    }

    // A stored "critical" level matches neither choice: none is checked, and a line says where it is set.
    const f = fixture({ subscribed: true, subId: 'a', sev: 'critical' });
    f.nx.ready();
    await settle();
    assert.deepStrictEqual(f.radios.map(r => r.checked), [false, false]);
    assert.strictEqual(f.els.nxSevNote.hidden, false, 'critical note shown');
    const g = fixture({ subscribed: true, subId: 'a', sev: 'warn' });
    g.nx.ready();
    await settle();
    assert.strictEqual(g.els.nxSevNote.hidden, true, 'no note for a choice on the card');

    // Before the subscriptions have loaded, a subscribed phone shows no state yet (no flash of "off").
    const h = fixture({ subscribed: true, subId: null });
    await h.nx.refresh();
    assert.strictEqual(h.els.nxState.textContent, '');
    assert.strictEqual(h.els.nxOn.disabled, true);

    console.log('notif simple state harness: ok');
}

main().catch(e => { console.error(e); process.exit(1); });
