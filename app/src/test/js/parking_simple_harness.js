'use strict';

// Run with: node app/src/test/js/parking_simple_harness.js
// The new interface's Parking page: nothing claimed or written that the car did not say, nothing hidden rebuilt,
// nothing in classic.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const web = p => fs.readFileSync(path.join(__dirname, '../../main/assets/web', p), 'utf8');
const src = ['parking-settings', 'parking', 'parking-simple'].map(f => web('shared/' + f + '.js')).join('\n');
const html = web('local/parking.html');
const en = JSON.parse(web('i18n/en.json')).parking.simple;

const NOW = new Date(2026, 11, 28, 18, 30).getTime(), H = 3600000;
class Clock extends Date {
    constructor(...a) { if (a.length) super(...a); else super(NOW); }
    static now() { return NOW; }
}

function el() {
    const cls = {}, attr = {};
    return { cls, attr, on: {}, textContent: '', innerHTML: '', value: '', checked: false, disabled: false, style: {}, dataset: {}, href: '',
        classList: { toggle(c, v) { cls[c] = v === undefined ? !cls[c] : !!v; }, add(c) { cls[c] = true; }, remove(c) { cls[c] = false; }, contains: c => !!cls[c] },
        setAttribute(k, v) { attr[k] = v; }, getAttribute: k => (k in attr ? attr[k] : null), removeAttribute(k) { delete attr[k]; },
        querySelector: () => null, querySelectorAll: () => [], closest: () => null, addEventListener(n, f) { this.on[n] = f; }, appendChild() { this.innerHTML += '<child>'; }, insertBefore() {}, focus() {} };
}

function open(ui, o) {
    const els = {}, state = Object.assign({ ui, embed: false, requests: [], toasts: [], asked: [], events: {}, timers: [], answer: true }, o);
    const get = id => (els[id] = els[id] || el());
    const on = (name, fn) => { (state.events[name] = state.events[name] || []).push(fn); };
    const sandbox = {
        console, Promise, Date: Clock, setTimeout: fn => { state.timers.push(fn); return 0; }, clearTimeout() {}, setInterval: fn => { state.tick = fn; }, clearInterval() {},
        location: { hash: state.hash || '' }, URL: { createObjectURL: () => 'blob:x', revokeObjectURL() {} }, scrollTo() {}, addEventListener: on,
        document: { hidden: false, activeElement: null, addEventListener: on, removeEventListener() {}, createElement: el, head: el(), body: el(),
            documentElement: { getAttribute: n => (n === 'data-od-ui' ? state.ui || null : n === 'data-android-embed' && state.embed ? '1' : null), hasAttribute: () => false },
            getElementById: id => (id === 'odAdvHere' ? null : get(id)), querySelector: () => null, querySelectorAll: () => [] },
        fetch: (url, options) => new Promise((resolve, reject) => { state.requests.push({ url, options: options || {}, resolve, reject }); }),
        BYD: {
            i18n: { t: (k, v) => k.replace('parking.simple.', '') + (v ? '(' + Object.values(v).join(',') + ')' : ''), plural: (k, n) => k.replace('parking.simple.', '') + '(' + n + ')', getLang: () => 'en', onChange() {} },
            units: { num: (v, d) => Number(v).toFixed(d), minuteSuffix: () => 'm', hourSuffix: () => 'h' }, theme: { attachMapTiles() {} },
            clock: { time: x => { const d = new Date(x); return ('0' + d.getHours()).slice(-2) + ':' + ('0' + d.getMinutes()).slice(-2); } },
            utils: { toast: m => state.toasts.push(m), confirmDialog: q => { state.asked.push(q.title); return Promise.resolve(state.answer); } }
        }
    };
    sandbox.window = sandbox;
    vm.runInNewContext(src, sandbox, { filename: 'parking.js' });
    return { els, state, get, sandbox, S: sandbox.Parking.shared.state };
}

const flush = async () => { for (let i = 0; i < 4; i++) await new Promise(r => setImmediate(r)); };
async function answer(env, match, body, status) {
    const r = env.state.requests.find(q => q.url.includes(match) && !q.done && (match.indexOf('config') >= 0 || q.options.method !== 'POST'));
    assert.ok(r, 'asked for ' + match);
    r.done = true;
    if (body === null) r.reject(new Error('offline'));
    else r.resolve({ ok: !status, status: status || 200, headers: { get: () => null }, blob: () => Promise.resolve({}), json: () => Promise.resolve(JSON.parse(JSON.stringify(body))) });
    await flush();
}
const reads = (env, match) => env.state.requests.filter(r => r.url.includes(match) && r.options.method !== 'POST').length;
const posts = env => env.state.requests.filter(r => r.options.method === 'POST');
const mode = async (env, ui) => { env.state.ui = ui; env.state.events['od:ui-mode'].forEach(f => f()); await flush(); };
const hidden = (env, id) => env.get(id).cls['ts-off'];

const session = o => Object.assign({ sessionId: 'a', startedMs: NOW - 4 * H, endedMs: NOW - H, open: false, endTrigger: 'door_open', gps: { lat: 48.85, lng: 2.12, accuracy: 8, quality: 'LIVE' },
    place: { short: 'Car Park' }, sentryState: 'armed', eventCount: 0, snapshots: {} }, o);
const EARLIER = session({ sessionId: 'b', startedMs: NOW - 30 * H, endedMs: NOW - 28 * H });
const status = o => Object.assign({ success: true, enabled: true, running: true, signageModels: true, current: null, latest: null, config: { enabled: true } }, o);
const GEO = { parking: { enabled: true, allowOnline: true, inherited: false } };

/** A page that has read everything; `latest` is the parking on the card. */
async function loaded(latest, o) {
    o = o || {};
    const env = open('ui' in o ? o.ui : 'simple', { embed: !!o.embed });
    env.sandbox.Parking.init();
    await answer(env, '/api/settings/geocoding', o.geo || GEO);
    await answer(env, '/api/parking/status', status(Object.assign(latest ? (latest.open ? { current: latest } : { latest }) : {}, o.status)));
    await answer(env, '/api/parking/sessions?', { success: true, sessions: o.rows || (latest ? [latest, EARLIER] : []), total: 2 });
    if (o.detail) await answer(env, '/api/parking/sessions/' + latest.sessionId, Object.assign({ session: latest, events: [], assets: {} }, o.detail));
    return env;
}

/** One parking opened by its link. `more()` is a tap on More details. */
async function one(s, o) {
    o = o || {};
    const env = open('ui' in o ? o.ui : 'simple', { hash: '#/session/' + s.sessionId, answer: o.answer !== false });
    env.sandbox.Parking.init();
    await answer(env, '/api/parking/sessions/' + s.sessionId, 'reply' in o ? o.reply : Object.assign({ session: s, events: [], neighbours: [], assets: {} }, o.detail), o.http);
    env.page = () => env.get('pkDetailView').innerHTML;
    env.more = () => { env.get('pkMoreToggle').on.click(); return env.get('pkMoreBody').innerHTML; };
    return env;
}

(async () => {
    // ---- classic: nothing drawn, nothing more read, its period kept
    {
        const env = await loaded(session(), { ui: null });
        assert.strictEqual(env.els.pkLastTitle, undefined);
        assert.strictEqual(env.S.days, 30);
        assert.strictEqual(env.state.requests.length, 3, 'status, list, addresses');
        assert.ok(env.get('pkSessions').innerHTML.includes('<child>'));
        env.sandbox.ParkingSimple.setEnabled({ checked: false });
        assert.strictEqual(posts(env).length, 1, 'classic saves at once');
        // A list that failed says it the classic way, and each interface its own way after a change.
        const bad = open(null);
        bad.sandbox.Parking.init();
        await answer(bad, '/api/parking/status', status());
        await answer(bad, '/api/parking/sessions?', null);
        assert.strictEqual(bad.get('pkEmptyState').style.display, 'flex');
        await mode(bad, 'advanced');
        assert.strictEqual(bad.get('pkEmptyState').style.display, 'none');
        await answer(bad, '/api/parking/sessions?', null);
        assert.ok(bad.get('pkEmptyState').style.display === 'none' && !hidden(bad, 'pkNote'));
        await mode(bad, null);
        await answer(bad, '/api/parking/sessions?', null);
        assert.strictEqual(bad.get('pkEmptyState').style.display, 'flex');
    }
    // ---- the period picked in classic comes back after Simple
    {
        const env = await loaded(session(), { ui: null });
        env.sandbox.Parking.quickFilter(7, null);
        await mode(env, 'simple');
        assert.strictEqual(env.S.days, 0);
        await mode(env, null);
        assert.strictEqual(env.S.days, 7);
    }
    // ---- a write that fails, with the car out of reach for good: every switch goes back
    for (const ui of ['simple', null]) {
        for (const [id, send, was] of [['parkingSnapshots', s => s.save('snapshots', false), true], ['parkingGeocodingEnabled', s => s.saveGeocoding('enabled', false), true]]) {
            const env = await loaded(session(), { ui }), input = env.get(id);
            assert.strictEqual(input.checked, was);
            input.checked = !was;
            send(env.sandbox.ParkingSettings); await flush();
            env.state.requests.forEach(r => r.reject(new Error('offline'))); await flush();
            env.state.requests.forEach(r => r.reject(new Error('offline'))); await flush();
            assert.strictEqual(input.checked, was, id);
        }
    }
    // ---- before any answer, and when none comes: no claim, no "first parking", settings not shown
    for (const fail of [null, { success: false }]) {
        const env = open('simple');
        env.sandbox.Parking.init();
        await flush();
        assert.ok(hidden(env, 'pkLast') && hidden(env, 'pkNote') && hidden(env, 'pkFirst'));
        assert.ok(!env.get('pkSettingsCard').cls['is-read'] && env.get('pkSettingsCard').cls['no-geo']);
        await answer(env, '/api/parking/status', fail);
        await answer(env, '/api/parking/sessions?', null);
        assert.strictEqual(env.get('pkNoteText').textContent, 'load_failed');
        assert.ok(!hidden(env, 'pkNote') && hidden(env, 'pkFirst'));
        assert.strictEqual(posts(env).length, 0);
        // An error reply later is not "off" either; a good one also fills the settings.
        env.state.tick(); await answer(env, '/api/parking/status', { success: false });
        assert.strictEqual(env.S.status, null);
        env.state.tick(); await answer(env, '/api/parking/status', status({ latest: session() }));
        assert.ok(env.get('pkSettingsCard').cls['is-read'] && !hidden(env, 'pkLast'));
    }
    // ---- the whole history, without rebuilding what Simple hides; the hero is not repeated below
    {
        const env = await loaded(session());
        assert.strictEqual(env.S.days, 0);
        assert.strictEqual(env.get('pkSessions').innerHTML, '');
        assert.strictEqual((env.get('pkRows').innerHTML.match(/ts-row/g) || []).length, 1);
        assert.ok(env.get('pkRows').innerHTML.includes('data-id="b"'));
        const before = env.state.requests.length;
        env.state.tick(); await answer(env, '/api/parking/status', status({ latest: session() }));
        assert.strictEqual(env.state.requests.length, before + 1, 'a quiet refresh reads the status only');
        // The same parking ends, or its clips change: only what that touches is read.
        env.state.tick(); await answer(env, '/api/parking/status', status({ latest: session({ eventCount: 1 }) }));
        assert.strictEqual(reads(env, 'sessions/a'), 2);
        await answer(env, 'sessions/a', null); await answer(env, 'sessions/a', null);
        env.state.tick(); await answer(env, '/api/parking/status', status({ latest: session({ eventCount: 1 }) }));
        assert.strictEqual(reads(env, 'sessions/a'), 3, 'a detail that failed is asked again');
        // Another parking began: the list is read again, once.
        let lists = reads(env, 'sessions?');
        env.state.tick(); await answer(env, '/api/parking/status', status({ current: session({ sessionId: 'c', open: true, endedMs: 0 }) }));
        assert.strictEqual(reads(env, 'sessions?'), lists + 1);
        await answer(env, 'sessions?', { success: true, sessions: [session(), EARLIER], total: 2 });
        env.state.tick(); await answer(env, '/api/parking/status', status({ latest: session({ sessionId: 'c', endedMs: NOW }) }));
        assert.strictEqual(reads(env, 'sessions?'), lists + 2, 'and when it ends');
        await answer(env, 'sessions?', { success: true, sessions: [session(), EARLIER], total: 2 });
        lists++;
        // Advanced and classic get the period back.
        await mode(env, 'advanced');
        assert.strictEqual(env.S.days, 30);
        assert.strictEqual(reads(env, 'sessions?'), lists + 2);
        await mode(env, null);
        assert.strictEqual(reads(env, 'sessions?'), lists + 2, 'same list in classic');
    }
    // ---- no event is not "nothing happened" when Sentry was not watching
    for (const [sentryState, eventCount, title] of [['armed', 0, 'no_sentry_events'], ['lock_wait', 0, 'no_sentry_info'], ['unknown', 0, 'no_sentry_info'], [undefined, 0, 'no_sentry_info'],
        ['surveillance_off', 0, 'not_watching'], ['suppressed_safe_zone', 0, 'not_watching'], ['surveillance_off', 2, 'sentry_events(2)']]) {
        const env = await loaded(session({ sentryState, eventCount }));
        assert.strictEqual(env.get('pkLastTitle').innerHTML, title, String(sentryState));
    }
    // ---- an end the car only guessed gives no time and no duration; a clock not set gives no date
    for (const endTrigger of ['recovered', 'superseded', 'disabled']) {
        const when = (await loaded(session({ endTrigger }))).get('pkLastWhen').innerHTML;
        assert.ok(when.includes('end_unknown') && !when.includes('17:30') && !when.includes('away'), when);
    }
    {
        const when = (await loaded(session({ clockUntrusted: true }))).get('pkLastWhen').innerHTML;
        assert.ok(when.includes('date_unknown') && !/\d\d:\d\d/.test(when), when);
        const lost = session({ clockUntrusted: true, snapshots: { arrivedMs: 5000 } });
        const strip = (await loaded(lost, { detail: { assets: { arrived: { mosaic: '/p/1' } } } })).get('pkStrip').innerHTML;
        assert.ok(strip.includes('you_parked') && !/\d\d:\d\d/.test(strip), strip);
        const row = (await loaded(session(), { rows: [session(), Object.assign({}, EARLIER, { endTrigger: 'recovered', eventCount: 3 })] })).get('pkRows').innerHTML;
        assert.ok(row.includes('events(3)') && row.includes('pk-long"></span>'), row);
    }
    // ---- a parking that ended: no map, no way to it; a list that failed is not a first parking
    {
        const env = await loaded(session());
        assert.ok(hidden(env, 'pkGo') && hidden(env, 'pkMap'));
        const bad = open('simple');
        bad.sandbox.Parking.init();
        await answer(bad, '/api/parking/status', status());
        await answer(bad, '/api/parking/sessions?', null);
        assert.ok(hidden(bad, 'pkFirst') && bad.get('pkNoteText').textContent === 'load_failed');
        bad.get('pkNoteBtn').onclick();
        assert.strictEqual(reads(bad, '/api/parking/status'), 2, 'Retry asks again');
    }
    // ---- a change made elsewhere reaches the switches too, not over a save made here meanwhile; not in classic
    {
        const other = status({ enabled: false, running: false, latest: session(), config: { enabled: false } });
        for (const [ui, saved, shown] of [['simple', false, false], ['simple', true, true], [null, false, true]]) {
            const env = await loaded(session(), { ui });
            env.state.tick();
            if (saved) { env.sandbox.ParkingSettings.save('snapshots', false); await answer(env, '/api/parking/config', { success: true, config: { enabled: true, snapshots: false } }); }
            await answer(env, '/api/parking/status', other);
            assert.strictEqual(env.get('parkingEnabled').checked, shown, ui + ' ' + saved);
        }
    }
    // ---- battery: only a change the gauge showed, and no double negative
    for (const [energy, text] of [[{ socDelta: -1, kwh: -0.8 }, 'used(1%)'], [{ socDelta: -0.2, kwh: -0.1 }, null], [{ socDelta: 30, kwh: 20, charged: true }, 'charged(+30%)'], [{ socDelta: 1, kwh: 0.5 }, null]]) {
        const env = await loaded(session({ energy: Object.assign({ measurable: true }, energy) })), sub = env.get('pkLastSub').innerHTML;
        assert.strictEqual(/used|charged/.test(sub), !!text, sub);
        if (text) assert.ok(sub.includes(text), sub);
    }
    // ---- the strip: the two most serious events, in time order; a photo at an unlock is not a return
    {
        const ev = (n, sev, o) => Object.assign({ filename: n + '.mp4', timestamp: NOW - 4 * H + n * 60000, peakSeverity: sev, cameras: ['rear'], personCount: 0 }, o);
        const detail = { events: [ev(4, 'NOTICE'), ev(3, 'CRITICAL', { personCount: 1 }), ev(2, 'NOTICE'), ev(1, 'ALERT')],
            assets: { arrived: { mosaic: '/p/1' }, returned: { mosaic: '/p/2' } } };
        const at = o => session(Object.assign({ eventCount: 4, snapshots: { arrivedMs: NOW - 4 * H, returnedMs: NOW - H - 60000 } }, o));
        let env = await loaded(at(), { detail }), strip = env.get('pkStrip').innerHTML;
        assert.deepStrictEqual(strip.match(/data-parking-clip="\d/g).map(x => x.slice(-1)), ['1', '3']);
        assert.ok(strip.includes('more(2)') && strip.includes('<bdi>Person</bdi> · <bdi>Rear</bdi>'));
        assert.ok(strip.indexOf('you_parked') < strip.indexOf('data-parking-clip') && strip.includes('came_back'));
        assert.strictEqual(env.S.last.events.length, 4, 'the clip opens from this page');
        strip = (await loaded(at({ endTrigger: 'recovered' }), { detail })).get('pkStrip').innerHTML;
        assert.ok(strip.includes('opened') && !strip.includes('came_back'));
        strip = (await loaded(at({ snapshots: { arrivedMs: NOW - 4 * H, returnedMs: NOW - 3 * H } }), { detail })).get('pkStrip').innerHTML;
        assert.ok(strip.includes('opened') && !strip.includes('came_back'));
    }
    // ---- parked now: where the car is; directions for a phone, not in the car; an old or rough position says so
    {
        const live = o => session(Object.assign({ open: true, endedMs: 0 }, o));
        let env = await loaded(live());
        assert.ok(!hidden(env, 'pkGo') && env.get('pkGo').href.includes('48.850000,2.120000'));
        assert.ok(env.get('pkLastTitle').innerHTML.includes('Car Park') && env.get('pkLast').cls['is-live']);
        assert.ok(!env.get('pkLastSaw').innerHTML.includes('pk-precision'));
        env = await loaded(live(), { embed: true });
        assert.ok(hidden(env, 'pkGo'));
        env = await loaded(live({ gps: { lat: 1, lng: 2, accuracy: 850, quality: 'LIVE' } }));
        assert.ok(env.get('pkLastSaw').innerHTML.includes('approx(850)'));
        env = await loaded(live({ gps: { lat: 1, lng: 2, accuracy: 8, quality: 'STALE' } }));
        assert.ok(env.get('pkLastSaw').innerHTML.includes('Location may be old'));
        env = await loaded(live({ gps: {}, place: null }));
        assert.ok(hidden(env, 'pkGo') && hidden(env, 'pkMap') && env.get('pkLastTitle').innerHTML.includes('Location unavailable'));
    }
    // ---- notes: off, not running, no address (asked only while nobody has chosen)
    {
        const off = { enabled: false, running: false, config: { enabled: false } }, noName = session({ place: null });
        let env = await loaded(session(), { status: off });
        assert.strictEqual(env.get('pkNoteText').textContent, 'off');
        env.get('pkNoteBtn').onclick(); env.get('pkNoteBtn').onclick();
        assert.deepStrictEqual(posts(env).map(r => r.options.body), ['{"enabled":true}'], 'one write for two taps');
        await answer(env, '/api/parking/config', { success: true, config: { enabled: true } });
        assert.ok(hidden(env, 'pkNote'), 'not a fault while it starts');
        env.state.timers.pop()(); await answer(env, '/api/parking/status', status({ running: false, latest: session() }));
        assert.strictEqual(env.get('pkNoteText').textContent, 'not_running');

        env = await loaded(null, { status: off });
        assert.ok(hidden(env, 'pkNote') && !hidden(env, 'pkFirstBtn') && env.get('pkFirstTitle').textContent === 'intro_title');
        env = await loaded(null);
        assert.ok(hidden(env, 'pkFirstBtn') && env.get('pkFirstTitle').textContent === 'first_title');

        const inherited = { parking: { enabled: false, allowOnline: false, inherited: true } };
        assert.ok(hidden(await loaded(noName, { geo: { parking: { enabled: false, allowOnline: false, inherited: false } } }), 'pkNote'), 'they said no');
        assert.ok(hidden(await loaded(session(), { geo: inherited }), 'pkNote'), 'every place has a name');
        for (const [button, sent] of [['pkNoteBtn', { enabled: true, allowOnline: true }], ['pkNoteNo', { enabled: false, allowOnline: false }]]) {
            env = await loaded(noName, { geo: inherited });
            assert.strictEqual(env.get('pkNoteText').textContent, 'no_address');
            env.get(button).onclick(); await flush();
            assert.deepStrictEqual(JSON.parse(posts(env)[0].options.body).parking, sent);
        }
    }
    // ---- one switch covers the online lookup in Simple, where it says so; Advanced keeps two
    for (const [ui, online] of [['simple', true], ['advanced', false]]) {
        const env = await loaded(session(), { ui, geo: { parking: { enabled: false, allowOnline: false, inherited: false } } });
        env.sandbox.ParkingSimple.setAddresses({ checked: true }); await flush();
        assert.strictEqual(JSON.parse(posts(env)[0].options.body).parking.allowOnline, online);
    }
    // ---- turning the history off ends the parking under way: asked of the car, and No or no answer changes nothing
    {
        const live = session({ open: true, endedMs: 0 });
        for (const [reply, answered, asked, sent] of [[status({ current: live }), false, 1, 0], [status({ current: live }), true, 1, 1], [status({ latest: session() }), true, 0, 1], [{ success: false }, true, 0, 0], [null, true, 0, 0]]) {
            const env = await loaded(session()), input = env.get('parkingEnabled');
            env.state.answer = answered;
            input.checked = false;
            env.sandbox.ParkingSimple.setEnabled(input);
            assert.ok(input.disabled && !posts(env).length, 'waits for the car');
            await answer(env, '/api/parking/status', reply);
            assert.strictEqual(env.state.asked.length, asked);
            assert.strictEqual(posts(env).length, sent);
            if (!sent) assert.ok(input.checked && !input.disabled, 'the switch is back on');
        }
    }
    // ---- one parking: Simple has its own, Advanced and classic keep theirs
    const clip = (n, o) => Object.assign({ filename: n + '.mp4', timestamp: NOW - 4 * H + n * 60000, peakSeverity: 'NOTICE', cameras: ['left'], personCount: 0, vehicleCount: 1 }, o);
    const beside = o => Object.assign({ side: 3, kind: 'NEIGHBOUR', classGroup: 'VEHICLE', confirmed: true, status: 'ARRIVED', frames: [] }, o);
    const FOUR = { mosaic: '/p/m', front: '/p/f', left: '/p/l' };
    for (const ui of [null, 'advanced']) {
        const env = await one(session(), { ui });
        assert.ok(env.page().includes('Neighbours') && !env.page().includes('pkMore') && env.page().includes('Recordings'));
        env.sandbox.confirm = () => false;
        env.get('pkDeleteBtn').on.click(); await flush();
        assert.strictEqual(env.state.asked.length, 0);
        await mode(env, 'simple');
        assert.ok(env.page().includes('pkMore') && env.state.requests.filter(r => r.url.endsWith('/sessions/a')).length === 1, 'drawn again, not read again');
        await mode(env, ui);
        assert.ok(!env.page().includes('pkMore'));
    }
    // ---- a parking that could not be read is not a missing one; classic says what it said
    for (const [ui, o, text, retry] of [['simple', { reply: null }, 'detail_failed', true], ['advanced', { reply: {}, http: 500 }, 'detail_failed', true], ['simple', { reply: {}, http: 404 }, 'detail_gone', true], [null, { reply: null }, 'No parking sessions yet', false]]) {
        const page = (await one(session(), Object.assign({ ui }, o))).page();
        assert.ok(page.includes(text) && page.includes('pkDetailRetry') === retry, page);
    }
    // ---- what happened: in order, one line for a vehicle and its clip, nothing of a vehicle the detector doubted
    {
        const at = m => NOW - 4 * H + m * 60000;
        const env = await one(session({ eventCount: 4 }), { detail: { events: [clip(30, { peakSeverity: 'ALERT' }), clip(20, { personCount: 1 }), clip(10)], assets: { arrived: FOUR }, neighbours: [
            beside({ arrivedMs: at(10), arrivalEvent: '10.mp4' }), beside({ status: 'DEPARTED', departedMs: at(20), departureEvent: '20.mp4' }), beside({ side: 1, classGroup: 'BIKE', status: 'DEPARTED', arrivedMs: at(5), departedMs: at(25), departureEvent: 'gone.mp4' }),
            beside({ side: 0, status: 'STILL_THERE' }), beside({ side: 2, confirmed: false, arrivedMs: at(7) }), beside({ kind: 'CLOSE_PASS', classGroup: 'PERSON', status: 'PASSED' })] } });
        const page = env.page(), list = page.slice(page.indexOf('id="pkHappened"'), page.indexOf('id="pkPhotos"'));
        assert.deepStrictEqual(list.match(/<b>.*?<\/b>/g).map(x => x.replace(/<[^>]*>/g, '')), ['arrived(Bike,where_right)', 'arrived(Vehicle,where_left)', 'Person · Left', 'left(Bike,where_right)', 'Vehicle · Left']);
        assert.strictEqual((list.match(/data-parking-clip/g) || []).length, 3);
        assert.ok(list.includes('left(Vehicle,where_left)'), 'said under the person of the same clip');
        assert.ok(list.includes('events.severity_alert') && list.includes('clips_gone'), 'four events, three clips left');
        assert.ok(page.includes('>4</div>') && /detail-stat-value">4<\/div><div class="detail-stat-label">vehicles/.test(page));
        // More details: written when opened, kept when the page is drawn again, closed for the next parking.
        assert.strictEqual(env.get('pkMoreBody').innerHTML, '');
        const more = env.more();
        assert.ok(more.includes('pk-lanes') && more.includes('/p/f') && more.includes('cameras') && more.includes('parkingSessionId=a'));
        const redrawn = () => { delete env.els.pkMoreBody; delete env.els.pkMoreToggle; };
        await mode(env, 'advanced'); redrawn(); await mode(env, 'simple');
        assert.ok(env.get('pkMoreBody').innerHTML.includes('pk-lanes'));
        redrawn(); env.state.events.hashchange.forEach(f => f());
        await answer(env, '/api/parking/sessions/a', { session: session(), events: [], neighbours: [], assets: {} });
        assert.strictEqual(env.get('pkMoreBody').innerHTML, '');
        assert.strictEqual(env.get('pkMoreToggle').attr['aria-expanded'], undefined);
    }
    // ---- nothing seen is said only when Sentry watched; guessed ends and unset clocks give no time
    {
        for (const [sentryState, title, watch, tile] of [['armed', 'no_sentry_events', true, true], ['unknown', 'no_sentry_info', true, false], ['lock_wait', 'no_sentry_info', true, false], ['surveillance_off', 'not_watching', false, false]]) {
            const page = (await one(session({ sentryState }))).page();
            assert.ok(page.includes(title) && page.includes('view=timeline') === watch && page.includes('Sentry events<') === tile, sentryState);
        }
        let page = (await one(session({ endTrigger: 'recovered' }))).page();
        assert.ok(page.includes('end_unknown') && !page.includes('17:30') && !page.includes('Parked for'));
        page = (await one(session({ clockUntrusted: true, eventCount: 1 }), { detail: { events: [clip(3)], assets: { arrived: FOUR } } })).page();
        assert.ok(page.includes('date_unknown') && !/\d\d:\d\d/.test(page) && !page.includes('view=timeline'), page);
        page = (await one(session({ gps: {}, place: null }))).page();
        assert.ok(page.includes('Location unavailable') && !page.includes('maps.google'));
        page = (await one(session({ open: true, endedMs: 0 }))).page();
        assert.ok(page.includes('since(14:30)') && !page.includes('pkDeleteBtn') && !page.includes('&end='));
    }
    // ---- leaving the page answers No to what it was asking
    {
        const env = await one(session()), closed = [];
        env.sandbox.BYD.utils._modalStack = [{}];
        env.sandbox.BYD.utils._dismissTopModal = v => { closed.push(v); env.sandbox.BYD.utils._modalStack.pop(); };
        env.state.events.hashchange.forEach(f => f());
        assert.deepStrictEqual(closed, [false]);
    }
    // ---- energy: "used" already says the direction, "charged" does not
    for (const [energy, text] of [[{ kwh: -0.82, socDelta: -1 }, '>0.82 kWh'], [{ kwh: -0.3, socDelta: 1, charged: true }, '>−0.30 kWh']]) {
        const more = (await one(session({ energy: Object.assign({ measurable: true, source: 'bms' }, energy) }))).more();
        assert.ok(more.includes(text), more);
    }
    // ---- the signs: what was read and how sure; read again only when the car can
    for (const [running, again] of [[true, true], [false, false]]) {
        const env = await one(session({ signageState: 'done', signage: { found: true, label: 'Level B2', level: 'B2', confidence: 0.86, evidence: [{ text: 'B2' }] } }));
        await answer(env, '/api/parking/status', status({ running }));
        const more = env.more();
        assert.ok(more.includes('“B2”') && more.includes('sure(86%)') && more.includes('<small class="pk-location">') && !more.includes('pk-card-title') && more.includes('pkReadAgainBtn') === again, more);
    }
    // ---- delete: asked first, sent once said yes
    for (const yes of [false, true]) {
        const env = await one(session(), { answer: yes });
        env.get('pkDeleteBtn').on.click(); await flush();
        assert.deepStrictEqual(env.state.asked, ['delete_title']);
        assert.strictEqual(env.state.requests.filter(r => r.options.method === 'DELETE').length, yes ? 1 : 0);
    }
    // ---- texts and markup
    {
        const used = new Set();
        for (const m of (web('shared/parking-simple.js') + html).matchAll(/parking\.simple\.([a-z_]+)/g)) used.add(m[1]);
        for (const m of web('shared/parking-simple.js').matchAll(/(?:ts|count)\(([^;]*?)\)/g)) for (const k of m[1].matchAll(/'([a-z_]+)'/g)) used.add(k[1]);
        for (const k of ['delete', 'deleted']) assert.ok(web('shared/parking.js').includes("'parking.simple." + k + "'")) || used.add(k);
        for (const m of web('shared/parking-simple.js').matchAll(/(?:add\([^\n]*|head\()'([a-z_]+)'\)/g)) used.add(m[1]);
        for (const side of ['front', 'right', 'rear', 'left', 'near']) used.add('where_' + side);
        for (const m of web('shared/parking-simple.js').match(/const key = failed[^;]*;/)[0].matchAll(/'([a-z_]+)'/g)) used.add(m[1]);
        for (const k of Object.keys(en)) assert.ok(used.has(k), 'unused text ' + k);
        for (const m of html.matchAll(/data-i18n="parking\.simple\.([a-z_]+)"/g)) assert.ok(en[m[1]], 'missing text ' + m[1]);
        const block = html.slice(html.indexOf('<div class="rec-new">'), html.indexOf('id="pkHero"'));
        for (const id of ['pkNote', 'pkLast', 'pkMap', 'pkFirst', 'pkGo']) assert.ok(new RegExp('class="[^"]*ts-off[^"]*" id="' + id + '"').test(block), id + ' starts hidden');
        assert.strictEqual((html.match(/class="setting-name[^>]* data-i18n="parking\.settings_/g) || []).length, 9, 'the search finds every setting by its name');
        assert.ok(!/class="[^"]*setting-desc[^"]*pk-new/.test(html), 'the menu script would add a second More, in classic too');
    }
    console.log('parking_simple_harness: OK');
})().catch(e => { console.error(e); process.exit(1); });
