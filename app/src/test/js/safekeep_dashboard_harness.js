const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const web = path.join(__dirname, '../../main/assets/web');
const common = fs.readFileSync(path.join(web, 'shared/safekeep-common.js'), 'utf8');
const source = fs.readFileSync(path.join(web, 'shared/safekeep-dashboard.js'), 'utf8');
const html = fs.readFileSync(path.join(web, 'local/index.html'), 'utf8');
function node() {
    return {
        hidden: true, children: [], text: '', style: {},
        get textContent() { return this.text; },
        set textContent(v) { this.text = v; this.children = []; },
        appendChild(n) { this.children.push(n); },
        setAttribute(k, v) { this[k] = v; }
    };
}
const elements = {};
['', 'State', 'Dot', 'Reason', 'Queue', 'Transfers'].forEach(suffix => {
    const id = 'dashSafeKeep' + suffix;
    assert.ok(html.includes('id="' + id + '"'));
    elements[id] = node();
});
assert.ok(html.includes('safekeep-dashboard.js?v=4'));
const cardMarkup = html.match(/<article[^>]*id="dashSafeKeep"[\s\S]*?<\/article>/)[0];
assert.ok(html.indexOf(cardMarkup) > html.indexOf('id="dashCards"'));
assert.match(cardMarkup, /data-card-id="safekeep"/);
assert.match(cardMarkup, /class="dash-card-grip"/);
assert.match(cardMarkup, /class="dash-card-kicker" data-i18n="safekeep.status_title"/);
assert.match(html, /\.dash-grid > \.dash-safekeep-card\s*\{\s*grid-column:\s*1 \/ -1;\s*\}/);
assert.match(html, /\.dash-safekeep-card\[hidden\]\s*\{\s*display:\s*none;\s*\}/);
assert.match(cardMarkup, /class="dash-charge-chip" role="status"/);
assert.match(cardMarkup, /class="dash-primary-btn dash-tile-link"/);
assert.ok(html.includes('safekeep-common.js?v=5'));
assert.ok(html.indexOf('safekeep-common.js?v=5') < html.indexOf('safekeep-dashboard.js?v=4'));
assert.ok(html.includes('BYD.safeKeepDashboard.init()'));

const timers = new Map();
let seq = 0, requests = 0, pending, language, visible;
const windowEvents = {};
const document = {
    hidden: true,
    getElementById: id => elements[id],
    createElement: node,
    addEventListener: (name, fn) => { if (name === 'visibilitychange') visible = fn; }
};
const BYD = {
    i18n: { t: key => key, onChange: fn => { language = fn; } },
    units: { num: n => String(n), size: (n, unit, digits) => n.toFixed(digits) + ' ' + unit }
};
const window = {
    BYD,
    addEventListener: (name, fn) => { windowEvents[name] = fn; },
    setTimeout: (fn, delay) => { timers.set(++seq, { fn, delay }); return seq; },
    clearTimeout: id => timers.delete(id),
    fetch: (url, opts) => {
        assert.equal(url, '/api/safekeep/status');
        assert.equal(opts.method, 'GET');
        requests++;
        return new Promise(resolve => { pending = resolve; });
    }
};
vm.runInNewContext(common, { window, BYD });
vm.runInNewContext(source, { window, document, BYD });
const dash = BYD.safeKeepDashboard;
const card = elements.dashSafeKeep;
const list = elements.dashSafeKeepTransfers;
const tick = () => new Promise(resolve => setImmediate(resolve));
async function reply(payload, ok = true) {
    await tick();
    pending({ ok, json: () => Promise.resolve(payload) });
    await tick();
}
const off = { enabled: false, state: 'off', destinations: [] };
const active = {
    enabled: true, state: 'uploading',
    destinations: [{ id: 'd', name: 'NAS' }],
    current: [{ name: '<clip>', dest: 'd', sent: 512, size: 1024, kbps: 1500 }],
    backlog: { evidence: { count: 2, bytes: 2048 }, tripExports: { count: 1 } }
};
function delay() {
    assert.equal(timers.size, 1);
    return [...timers.values()][0].delay;
}

(async () => {
    dash.init();
    dash.init();
    await tick();
    assert.equal(requests, 0);
    document.hidden = false;
    // No visibilitychange: focus/pageshow must start the initial load, only once.
    windowEvents.focus();
    windowEvents.pageshow();
    await reply(off);
    assert.equal(requests, 1);
    assert.equal(card.hidden, true);
    assert.equal(timers.size, 0);

    const inFlight = dash.refresh();
    assert.equal(dash.refresh(), inFlight);
    await reply(active);
    assert.equal(card.hidden, false);
    assert.equal(elements.dashSafeKeepState.textContent, 'Uploading');
    assert.match(elements.dashSafeKeepQueue.textContent, /Queue: 3/);
    assert.equal(elements.dashSafeKeepDot.className, 'ic_status_dot dot-active');
    assert.equal(list.children[0].children[0].textContent, '<clip> → NAS');
    const bar = list.children[0].children[2];
    assert.equal(bar.className, 'dash-mini-bar');
    assert.equal(bar['aria-valuenow'], '50');
    assert.equal(bar.children[0].style.width, '50%');
    assert.match(list.children[0].children[1].textContent, /1.5 Mbps/);
    assert.equal(delay(), 3000);
    const same = list.children[0];
    dash.refresh();
    await reply(active);
    assert.equal(list.children[0], same);

    for (const state of ['needs_auth', 'quota_full']) {
        dash.refresh();
        await reply({ ...active, state: 'waiting', destinations: [{ id: 'd', state }], current: [] });
        assert.equal(elements.dashSafeKeepState.textContent, 'CHECK');
        assert.equal(elements.dashSafeKeepDot.className, 'ic_status_dot dot-warn');
        assert.equal(elements.dashSafeKeepReason.textContent, state === 'needs_auth'
            ? 'Sign-in expired — reconnect the storage' : 'Storage is full');
    }
    dash.refresh();
    await reply({ ...active, state: 'waiting', reason: 'dest_auth_retry', current: [],
        destinations: [{ id: 'd', state: 'auth_retry', waitReason: 'dest_auth_retry', retryInSeconds: 3570 }] });
    assert.equal(elements.dashSafeKeepState.textContent, 'CHECK');
    assert.equal(elements.dashSafeKeepReason.textContent,
        'SFTP login rejected — will retry automatically · Retry eligible in 3570s');
    dash.refresh();
    await reply({ ...active, state: 'waiting', reason: 'dest_auth_retry', current: [],
        destinations: [{ id: 'd', state: 'auth_retry', retryInSeconds: 0 }] });
    assert.equal(elements.dashSafeKeepReason.textContent, 'SFTP login rejected — will retry automatically');
    dash.refresh();
    await reply({ ...active, state: 'waiting', reason: 'NETWORK', current: [],
        destinations: [{ id: 'other', state: 'ok', waitReason: 'backoff', retryInSeconds: 5 },
            { id: 'd', state: 'ok', waitReason: 'NETWORK', retryInSeconds: 27 }] });
    assert.equal(elements.dashSafeKeepReason.textContent, 'Connection problem; retrying · Retry eligible in 27s');
    dash.refresh();
    await reply({ ...active, state: 'waiting', reason: 'waiting_wifi', current: [],
        destinations: [{ id: 'd', state: 'ok', waitReason: 'NETWORK', retryInSeconds: 27 }] });
    assert.equal(elements.dashSafeKeepReason.textContent, 'Waiting for Wi-Fi');
    dash.refresh();
    await reply({ ...active, backlog: { evidence: { count: 2, failed: 1 } } });
    assert.equal(elements.dashSafeKeepState.textContent, 'CHECK');
    assert.match(elements.dashSafeKeepQueue.textContent, /1 failed/);

    for (const [reason, text] of [
        ['backoff', 'Retrying shortly'],
        ['NETWORK', 'Connection problem; retrying'],
        ['connection_refused', 'Storage connection refused; check the server address, port and firewall. Retrying automatically.']
    ]) {
        dash.refresh();
        await reply({ ...active, state: 'waiting', reason, current: [] });
        assert.equal(elements.dashSafeKeepState.textContent, 'Waiting');
        assert.equal(elements.dashSafeKeepReason.textContent, text);
    }
    dash.refresh();
    await reply({ ...active, state: 'waiting', reason: 'event_recording', current: [] });
    assert.equal(elements.dashSafeKeepReason.textContent, 'Paused while an event is recording');
    assert.equal(list.children.length, 0);
    assert.equal(delay(), 15000);
    BYD.i18n.t = key => key === 'safekeep.st_waiting' ? 'Translated' : key;
    language();
    assert.equal(elements.dashSafeKeepState.textContent, 'Translated');

    dash.refresh();
    await reply(active);
    dash.refresh();
    await reply({}, false);
    assert.equal(card.hidden, false);
    assert.equal(elements.dashSafeKeepState.textContent, 'Could not load SafeKeep');
    assert.equal(list.children.length, 0);
    assert.equal(delay(), 60000);

    document.hidden = true;
    visible();
    assert.equal(timers.size, 0);
    const before = requests;
    dash.refresh();
    await tick();
    assert.equal(requests, before);
    document.hidden = false;
    visible();
    await reply({ ...active, destinations: [], state: 'idle' });
    assert.match(elements.dashSafeKeepReason.textContent, /Connect your first storage/);
    dash.refresh();
    await reply(off);
    assert.equal(card.hidden, true);
    assert.equal(timers.size, 0);
    document.hidden = true;
    visible();
    document.hidden = false;
    visible();
    await reply(off);
    assert.equal(timers.size, 0);
    dash.refresh();
    await reply(active);
    assert.equal(card.hidden, false);
    assert.equal(delay(), 3000);
    console.log('SafeKeep dashboard regression checks passed');
})().catch(error => { console.error(error); process.exitCode = 1; });
