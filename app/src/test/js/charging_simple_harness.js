'use strict';

// Run with: node app/src/test/js/charging_simple_harness.js
// The new interface's Charging page: one month, one charge, figures only as sure as their charges, nothing written
// or claimed that the car did not say, nothing in classic.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const web = p => fs.readFileSync(path.join(__dirname, '../../main/assets/web', p), 'utf8');
const src = web('shared/charging.js') + '\n' + web('shared/charging-simple.js') + '\n;this.page = CHARGING;';
const html = web('local/charging.html');
const en = JSON.parse(web('i18n/en.json')).charge.simple;

const NOW = new Date(2026, 11, 28, 18, 30).getTime();
class Clock extends Date {
    constructor(...a) { if (a.length) super(...a); else super(NOW); }
    static now() { return NOW; }
}
const MONTH = (y, m) => 'from=' + new Date(y, m, 1).getTime() + '&to=' + (new Date(y, m + 1, 1).getTime() - 1);

function el() {
    const cls = {}, attr = {};
    return { cls, attr, textContent: '', innerHTML: '', value: '', checked: false, disabled: false, style: {}, dataset: {},
        classList: { toggle(c, v) { cls[c] = v === undefined ? !cls[c] : !!v; }, add(c) { cls[c] = true; }, remove(c) { cls[c] = false; }, contains: c => !!cls[c] },
        setAttribute(k, v) { attr[k] = v; }, getAttribute: k => (k in attr ? attr[k] : null),
        querySelector: () => null, querySelectorAll: () => [], closest: () => null, addEventListener() {}, appendChild() {}, getBoundingClientRect: () => ({ top: 900 }), focus() {} };
}

function open(ui) {
    const els = {}, cards = [el(), el()];
    const state = { ui, requests: [], toasts: [], asked: [], events: {}, answer: true, scrolled: 0 };
    const get = id => (els[id] = els[id] || el());
    const sandbox = {
        console, Promise, Date: Clock, setTimeout: () => 0, clearTimeout() {},
        addEventListener: (name, fn) => { state.events[name] = fn; }, scrollBy: (x, y) => { state.scrolled += y; },
        document: { addEventListener: (name, fn) => { state.events[name] = fn; }, documentElement: { hasAttribute: () => !!state.ui, getAttribute: () => state.ui || null },
            getElementById: get, querySelector: () => null, querySelectorAll: s => (s === '.cs-cfg' ? cards : []), createElement: el },
        fetch: (url, options) => new Promise((resolve, reject) => {
            state.requests.push({ url, options: options || {}, resolve, reject });
        }),
        BYD: {
            i18n: { t: (k, v) => k.replace('charge.simple.', '') + (v ? '(' + Object.values(v).join(',') + ')' : ''), plural: (k, n) => 'charges(' + n + ')', getLang: () => 'en', onChange: fn => { state.language = fn; } },
            units: { money: (v, s, d) => s + v.toFixed(d), num: (v, d) => Number(v).toFixed(d), dist: v => Math.round(v) + ' km', minuteSuffix: () => 'm', hourSuffix: () => 'h' },
            clock: { time: d => ('0' + d.getHours()).slice(-2) + ':' + ('0' + d.getMinutes()).slice(-2) },
            utils: { toast: m => state.toasts.push(m), confirmDialog: o => { state.asked.push(o.title); return Promise.resolve(state.answer); } }
        }
    };
    sandbox.window = sandbox;
    sandbox.scrollTo = (x, y) => { sandbox.scrollY = y; };
    sandbox.scrollY = 0;
    state.sandbox = sandbox;
    vm.runInNewContext(src, sandbox, { filename: 'charging.js' });
    const p = sandbox.page;
    const drawCards = p._renderSessionCards;
    // Classic drawing is not under test.
    ['_renderLiveTile', '_renderSummaryCharts', '_renderSessionCards', '_renderSummaryStrip', '_showSkeleton', '_hideSkeleton', 'renderTariffs',
        '_renderLocationFilterControl', '_renderTariffFallbackNote', '_ensureLocationSessions', '_syncTabPresentation', '_repaintAll', '_nameAdvancedTile',
        '_pageIsVisible', 'renderCircleGauge', '_clearDetailHoverState'].forEach((name) => { if (name in p) p[name] = () => {}; });
    state.drawn = 0;
    p._renderDetailCharts = () => { state.drawn++; };
    p.currency = '€';
    return { p, els, state, cards, get, sandbox, drawCards };
}

const flush = () => new Promise(r => setImmediate(() => setImmediate(r)));
const reply = (body, copy) => ({ ok: true, status: 200, headers: { get: () => (copy ? '1' : null) }, json: () => Promise.resolve(JSON.parse(JSON.stringify(body))) });   // the page marks what it reads
async function answer(env, match, body, copy) {
    const i = env.state.requests.findIndex(r => r.url.includes(match) && !r.done);
    assert.ok(i >= 0, 'asked for ' + match);
    env.state.requests[i].done = true;
    env.state.requests[i].resolve(reply(body, copy));
    await flush();
}
const posts = env => env.state.requests.filter(r => r.options.method === 'POST');

const HOME = { id: 't1', label: 'Home', lat: 48.85, lng: 2.12, radiusM: 150, acRate: 0.18, currency: '€', enabled: true };
const WORK = { id: 't2', label: 'Work', lat: 48.89, lng: 2.24, radiusM: 150, acRate: 0.12, currency: '€', enabled: true };
const row = o => Object.assign({ id: 1, startTime: new Date(2026, 11, 20, 22, 0).getTime(), endTime: new Date(2026, 11, 21, 2, 40).getTime(), inProgress: false, startSoc: 40, endSoc: 80, energyAdded: 30, energySource: 'metered_counter',
    energyIncomplete: false, energyEstimated: false, powerDataQuality: 'valid', isDc: false, cost: 5, currency: '€', durationMinutes: 280, lat: null, lng: null, placeLabel: null, tariffId: '', tariffLabel: '' }, o);
const atHome = { lat: HOME.lat, lng: HOME.lng }, atWork = { lat: WORK.lat, lng: WORK.lng };
const summary = o => Object.assign({ lifetimeSessions: 61, lifetimeEnergyKwh: 1874, live: { charging: false, socPercent: 64, rangeKm: 267, sohPercent: 97 } }, o);
const CONFIG = { success: true, config: { enabled: true, electricityRate: 0.25, currency: '€' } };
const TARIFFS = { success: true, tariffs: [HOME, WORK] };

/** A page in Simple that has read its settings, places and month. */
async function loaded(rows, o) {
    const env = open('simple');
    const { p } = env;
    p._simpleInit();
    p.loadConfig(); p.loadTariffs(); p._loadCurrentLivePair();
    const copy = o && o.copy;
    await answer(env, '/api/charging/config', CONFIG, copy);
    await answer(env, '/api/charging/tariffs', TARIFFS, copy);
    await answer(env, '/api/charging/overview', { success: true, summary: summary(o && o.summary), sessions: rows }, copy);
    return env;
}

(async () => {
    // ---- classic: nothing changes
    {
        const { p, state, get } = open(null);
        assert.strictEqual(p._simpleKey('charge.tariff_saved'), 'charge.tariff_saved');
        assert.strictEqual(p._simpleHoldSave(), false);
        p.summaryCache = summary({ live: { charging: true } });
        assert.strictEqual(p._simpleHoldSave(), false);
        p._drawSimple();
        await flush();
        assert.strictEqual(get('chNote').cls['ts-off'], undefined);
        p._simpleMode();
        assert.strictEqual(p._periodKey(), 'days=7');
        assert.strictEqual(p.pageSize, 20);
        assert.strictEqual(state.requests.length, 0);
    }
    // ---- the car app makes the switch after the page has started: it is named then too
    {
        const { p, state } = open('simple');
        let named = 0;
        p._nameAdvancedTile = () => { named++; };
        p._simpleInit();
        state.events['app-shell:ready']();
        assert.strictEqual(named, 2);
    }
    // ---- the month: bounds, arrows, filters hidden here do not stay in force
    {
        const env = open('simple'), { p, state } = env;
        p.locationTariffFilter = 't1';
        p.sortOrder = 'energy';
        p.setLocationFilter = id => { p.locationTariffFilter = id; };
        p._simpleInit();
        assert.strictEqual(p._periodKey(), MONTH(2026, 11));
        assert.strictEqual(p.pageSize, 200);
        assert.strictEqual(p.locationTariffFilter, '');
        assert.strictEqual(p.sortOrder, 'recent');
        p.simpleMonth(1);
        assert.strictEqual(state.requests.length, 0, 'no month after this one');
        p.simpleMonth(-1);
        assert.strictEqual(p._periodKey(), MONTH(2026, 10));
        assert.ok(state.requests[0].url.includes(MONTH(2026, 10) + '&limit=200'));
        for (let i = 0; i < 11; i++) p.simpleMonth(-1);
        assert.strictEqual(p._periodKey(), MONTH(2025, 11), 'back over the new year');
        let exported;
        env.p.exportCsv = function () { exported = this._periodQuery() + (this.locationTariffFilter || ''); };
        p.exportCsv();
        assert.strictEqual(exported, MONTH(2025, 11), 'the export is the month shown, unfiltered');
        state.ui = 'advanced';
        let places = 0;
        p._renderTariffFallbackNote = () => { places++; };
        state.requests.length = 0;
        p._pageIsVisible = () => true;
        state.events['od:ui-mode']();
        assert.strictEqual(p._periodKey(), 'days=7', 'Advanced returns to the classic period');
        assert.strictEqual(p.pageSize, 20, 'Advanced reads what classic reads');
        assert.ok(/bootstrap\?days=7&.*limit=20$/.test(state.requests[0].url) && state.requests.length === 1, 'everything once, settings included: ' + state.requests.map(r => r.url));
        assert.strictEqual(places, 1, 'the saved places are worded again');
        // A range picked by hand is still there after a look at the month.
        [p._rangeFrom, p._rangeTo] = [111, 222];
        for (const ui of ['simple', 'advanced']) { state.ui = ui; state.events['od:ui-mode'](); }
        assert.strictEqual(p._periodKey(), 'from=111&to=222');
    }
    // ---- a charge under way with recording off has no row: it is not asked for at each refresh
    for (const [enabled, asked] of [[true, 1], [false, 0]]) {
        const { p, state } = await loaded([], { summary: { live: { charging: true } } });
        p._configBaseline.enabled = enabled;
        state.requests.length = 0;
        p._findOpen();
        assert.strictEqual(state.requests.length, asked);
    }
    // ---- the line of all charges follows the same marks as the month
    for (const [lifetime, text] of [[{}, '1874'], [{ lifetimeEstimatedSessions: 1 }, '\u200e~1874'], [{ lifetimeEstimatedSessions: 1, lifetimeIncompleteSessions: 1 }, 'at_least(1874)']]) {
        const { p, get } = await loaded([row()], { summary: lifetime });
        p.renderSimple();
        assert.ok(get('chAllValue').innerHTML.includes('<bdi>' + text + '\u00a0kWh'), get('chAllValue').innerHTML);
    }
    // ---- the classic list, hidden in Simple, is not built there; Advanced and classic have it
    for (const [ui, built] of [['simple', 0], ['advanced', 3], [null, 3]]) {
        const { p, get, state, drawCards } = await loaded([row(), row({ id: 2 }), row({ id: 3 })]);
        state.ui = ui;
        p._simpleMode();
        p._dateKey = d => d.toDateString();
        let cards = 0;
        get('sessionList').appendChild = () => { cards++; };
        get('sessionList').innerHTML = 'cards of before';
        p._renderSessionCards = drawCards;
        p._applySessions(p.sessions, 0);
        assert.strictEqual(cards, built, (ui || 'classic') + ' cards');
        assert.strictEqual(get('sessionList').innerHTML, '', 'no old card is kept');
    }
    // ---- a slow reply for the month left is dropped; a month not read yet shows no old figure
    {
        const env = await loaded([row()]);
        const { p, get } = env;
        p.renderSimple();
        assert.ok(get('chMonthBody').innerHTML.includes('€5.00'));
        p.simpleMonth(-1);
        await flush();
        assert.ok(!get('chMonthBody').innerHTML.includes('€5.00') && get('chMonthBody').innerHTML.includes('skeleton'), 'no old figures under the new title');
        p.simpleMonth(-1);
        await answer(env, MONTH(2026, 10) + '&limit=200', { success: true, summary: summary(), sessions: [row({ cost: 111 })] });
        assert.ok(!get('chMonthBody').innerHTML.includes('111'), 'November came after October was asked');
        await answer(env, MONTH(2026, 9) + '&limit=200', { success: true, summary: summary(), sessions: [] });
        assert.ok(get('chMonthBody').innerHTML.includes('none('), 'an empty month says so');
        assert.strictEqual(get('chNext').disabled, false);
        await answer(env, 'from=0&to=' + (new Date(2026, 9, 1).getTime() - 1) + '&limit=1', { success: true, sessions: [] });
        assert.strictEqual(get('chPrev').disabled, true, 'nothing older');
    }
    // ---- figures: poisoned, incomplete and estimated charges
    {
        const { p, get } = await loaded([
            row({ id: 1, energyAdded: 30, cost: 6 }),
            row({ id: 2, energyAdded: 50, cost: null, powerDataQuality: 'poisoned' }),
            row({ id: 3, energyAdded: 10, cost: 2, energyIncomplete: true }),
            row({ id: 4, energyAdded: null, endSoc: 40, cost: null })]);
        p.renderSimple();
        const month = get('chMonthBody').innerHTML;
        assert.ok(month.includes('<b>at_least(€8.00)</b>') && month.includes('priced(2,3)'), 'an empty plug-in is not a charge');
        assert.ok(month.includes('at_least(40)\u00a0<small>kWh'), 'the contradictory reading is left out, the partial one is a minimum');
        assert.ok(month.includes('<b>\u200e~€0.20</b>'), 'a ratio of minimums is only approximate');
        assert.ok(month.includes('unreadable'));
        const list = get('chList').innerHTML;
        assert.ok(list.includes('</bdi>\u00a0· <bdi>'), 'each fact keeps its own direction');
        assert.ok(!list.includes('50.0') && list.includes('nothing_added') && list.includes('at_least(10.0)\u00a0kWh'));
    }
    {
        const { p, get } = await loaded([
            row({ id: 1, cost: 4, currency: '€' }),
            row({ id: 2, cost: 2, currency: 'CHF', energyEstimated: true })]);
        p.renderSimple();
        const month = get('chMonthBody').innerHTML;
        assert.ok(month.includes('€4.00<br>\u200e~CHF2.00'), 'no sum across currencies, and only its own mark on each');
        assert.ok(!month.includes('average') && !month.includes('cs-part'));
    }
    // ---- the split adds up, and a cost typed by hand at home is still at home
    {
        const { p, get } = await loaded([
            row(Object.assign({ id: 1, tariffId: 't1', cost: 5.004 }, atHome)),
            row(Object.assign({ id: 2, cost: 4.004 }, atHome)),
            row(Object.assign({ id: 3, tariffId: 't2', cost: 2.004 }, atWork)),
            row({ id: 4, cost: 24.504, lat: 47, lng: 1 }),
            row(Object.assign({ id: 5, cost: null }, atHome))]);
        p.renderSimple();
        const month = get('chMonthBody').innerHTML;
        assert.ok(month.includes('<b>€35.50</b>'));
        const lines = month.split('<div class="cs-part">').slice(1).map(s => s.match(/<b[^>]*>([^<]*)<\/b><span>.*?<\/span><b>€([\d.]+)/));
        assert.deepStrictEqual(lines.map(m => m[1]), ['Home', 'Work', 'other']);
        assert.deepStrictEqual(lines.map(m => m[2]), ['9.00', '2.00', '24.50']);
        assert.ok(month.split('cs-part')[1].includes('priced(2,3)'), 'nor does a place hide a charge without a price');
        assert.ok(!get('chAllValue').innerHTML.includes('charges('), 'the car counts plugs that added nothing');
    }
    {
        const { p, get } = await loaded([row({ id: 1, tariffId: 't1', cost: 8, lat: 47, lng: 1, placeLabel: 'A13' }), row(Object.assign({ id: 2 }, atWork))]);
        p.renderSimple();
        const month = get('chMonthBody').innerHTML;
        assert.ok(!month.includes('Home') && month.includes('Work') && month.includes('>other</b>'), "priced by Home's default price, but not made there");
        assert.ok(get('chList').innerHTML.includes('A13') && !get('chList').innerHTML.includes('Home'));
    }
    // ---- a charge not ended yet is in no total, and its month says so
    for (const [month, start, says] of [[11, 27, true], [10, 30, true], [11, 0, false]]) {
        const under = row({ id: 9, inProgress: true, startTime: new Date(2026, month, start || -1, 23).getTime() });
        const env = await loaded([], { summary: { live: { charging: true } } });
        const { p, get } = env;
        await answer(env, 'days=0&limit=5', { success: true, sessions: [under] });
        if (month === 10) {
            p.simpleMonth(-1);
            await answer(env, MONTH(2026, 10) + '&limit=200', { success: true, summary: summary({ live: { charging: true } }), sessions: [under] });
        }
        p.renderSimple();
        const body = get('chMonthBody').innerHTML;
        assert.deepStrictEqual([body.includes('current'), body.includes('none(')], [says, !says], 'month ' + month + ' start ' + start);
    }
    // ---- a part of a cent is not free; the cap is said; no price set: the button
    {
        const { p, get } = await loaded([row({ cost: 0.0036 })]);
        p.renderSimple();
        assert.ok(!get('chList').innerHTML.includes('free') && !get('chMonthBody').innerHTML.includes('free'));
        p.sessions = Array.from({ length: 200 }, (_, i) => row({ id: i, cost: null }));
        p.electricityRate = 0;
        p.renderSimple();
        assert.ok(get('chMonthBody').innerHTML.includes('capped') && get('chMonthBody').innerHTML.includes('simplePrice()'));
    }
    // ---- a name typed by someone is text, never markup
    {
        const bad = '<img src=x>', live = { charging: true };
        const env = await loaded([row(Object.assign({ id: 1 }, atHome)), row({ id: 2, placeLabel: bad }),
            row(Object.assign({ id: 9, inProgress: true, tariffLabel: bad, electricityRate: 1 }, atHome))], { summary: { live } });
        const { p, get } = env;
        p.tariffs = [Object.assign({}, HOME, { label: bad })];
        p.renderSimple();
        p.showDetail(9);
        await flush();
        ['chList', 'chMonthBody', 'chNowWhere', 'chDetailUnder', 'chDetailFigures'].forEach(id => {
            assert.ok(get(id).innerHTML.includes('&lt;img') && !get(id).innerHTML.includes('<img'), id);
        });
    }
    // ---- the answer about a month already left says nothing of the month shown
    {
        const env = await loaded([row()]);
        const { p, get } = env;
        p.simpleMonth(-1);
        await answer(env, 'from=0&to=' + (new Date(2026, 11, 1).getTime() - 1) + '&limit=1', { success: true, sessions: [] });
        p.renderSimple();
        assert.strictEqual(get('chPrev').disabled, false);
    }
    // ---- a saved copy after a real read takes the settings away; the car's next answer reads them again
    {
        const env = await loaded([row()]);
        const { p, cards, state } = env;
        p._applyConfig({ enabled: false, electricityRate: 0.11, savedCopy: true });
        await flush();
        assert.ok(cards.every(c => !c.cls['is-read']));
        const before = state.requests.length;
        p._loadCurrentLivePair();
        await answer(env, '/api/charging/overview', { success: true, summary: summary(), sessions: [row()] });
        assert.ok(state.requests.slice(before).some(r => r.url.includes('/api/charging/config')));
    }
    // ---- settings: hidden until the car gave them; a saved copy claims nothing
    {
        const env = await loaded([row()]);
        env.p.renderSimple();
        assert.ok(env.cards.every(c => c.cls['is-read']));
    }
    {
        const live = { charging: true, socPercent: 47 };
        const env = await loaded([row()], { copy: true, summary: { live } });
        const { p, get, cards, state } = env;
        p._configBaseline = { enabled: false };
        p.renderSimple();
        assert.ok(cards.every(c => !c.cls['is-read']), 'settings of a saved copy are not offered');
        assert.ok(get('chNow').cls['ts-off'] && get('chBattery').cls['ts-off'] && get('chNote').cls['ts-off'], 'nothing live, no Turn on');
        assert.ok(!state.requests.some(r => r.url.includes('days=0')));
    }
    {
        const env = open('simple');
        env.p._simpleInit();
        env.p._loadCurrentLivePair();
        env.state.requests[0].reject(new Error('down'));
        await flush();
        assert.strictEqual(env.get('chNoteText').textContent, 'load_failed');
        assert.ok(env.cards.every(c => !c.cls['is-read']));
        assert.strictEqual(env.get('chMonthBody').innerHTML, '', 'a failed read is not an empty month');
    }
    // ---- the charge under way, from another month: cost first, tappable through its own row
    {
        const live = { charging: true, socPercent: 47, sessionKwh: 9.6, sessionEnergySource: 'metered_counter', timeToFullMin: 1600 };
        const env = await loaded([], { summary: { live } });
        const { p, get } = env;
        await answer(env, 'days=0&limit=5', { success: true, sessions: [row(Object.assign({ id: 9, inProgress: true, energyAdded: 9.6, cost: 1.73 }, atHome))] });
        let shown;
        p.showDetail = id => { shown = id; };
        p.renderSimple();
        assert.strictEqual(get('chNowTitle').textContent, 'so_far(€1.73)');
        assert.ok(get('chNowWhere').innerHTML.includes('Home'));
        assert.ok(get('chNowCells').innerHTML.includes('left(26h 40m)') && get('chNowCells').innerHTML.includes('added(9.6)'));
        assert.strictEqual(get('chNowBtn').disabled, false);
        get('chNowBtn').onclick();
        assert.strictEqual(shown, 9);
    }
    // ---- recording: Turn on writes one key and shows only what the car confirmed
    {
        const env = await loaded([row()]);
        const { p, get, state } = env;
        p._configBaseline.enabled = false;
        p.renderSimple();
        assert.strictEqual(get('chNoteText').textContent, 'off');
        get('chNoteBtn').onclick();
        assert.strictEqual(posts(env).length, 1);
        assert.strictEqual(posts(env)[0].options.body, '{"enabled":true}');
        assert.strictEqual(p._configBaseline.enabled, false);
        await answer(env, '/api/charging/config', { success: false });
        assert.deepStrictEqual(state.toasts, ['turn_on_failed']);
        assert.strictEqual(p._configBaseline.enabled, false);
    }
    // ---- stopping recording: the car is asked if a charge is under way, whatever the page believes
    for (const [charging, answered, yes, asked, sent] of [[true, true, false, 1, 0], [true, true, true, 1, 1], [false, true, false, 0, 1], [true, false, true, 0, 0]]) {
        const env = await loaded([row()]);
        const { p, state, get } = env;
        get('chargingEnabled').checked = false;
        p._dirtyConfigBody = () => ({ enabled: false });
        p._readConfigForm = () => ({ enabled: false });
        state.answer = yes;
        p.saveSettings();
        assert.strictEqual(posts(env).length, 0);
        await answer(env, '/api/charging/summary', { success: answered, summary: summary({ live: { charging } }) });
        assert.deepStrictEqual([state.asked.length, posts(env).length, state.toasts.length], [asked, sent, answered ? 0 : 1]);
    }
    // ---- clearing the history is asked first
    for (const yes of [false, true]) {
        const env = await loaded([row()]);
        env.state.answer = yes;
        env.p.clearHistory();
        await flush();
        assert.deepStrictEqual([env.state.asked, posts(env).length], [['clear_title'], yes ? 1 : 0]);
    }
    // ---- an unsaved place is not dropped by opening another; its currency is its own
    {
        const env = await loaded([row()]);
        const { p, get, state } = env;
        const editor = get('tariffEditor');
        editor.style.display = 'none';
        p._setTariffError = () => {};
        p._renderTariffLocText = () => {};
        p.openTariffEditor(Object.assign({}, HOME, { currency: 'CHF' }));
        get('tariffAcRateInput').value = '0.3';
        p.openTariffEditor(WORK);
        assert.strictEqual(p._editingTariff.id, 't1');
        assert.deepStrictEqual(state.toasts, ['finish_place']);
        assert.strictEqual(state.scrolled, 760, 'brought up, clear of the strip');
        p.currency = '€';
        p.saveTariff();
        assert.strictEqual(JSON.parse(posts(env)[0].options.body).currency, 'CHF');
    }
    // ---- one charge: date and time as title, cost first, opened at the top and left where the list was
    {
        const env = await loaded([row(Object.assign({ id: 7, avgPower: 6.7, peakPower: 7.2, rangeGained: 232, electricityRate: 0.18, tariffId: 't1', tariffLabel: 'Home', tempAvg: 22, startOdometerKm: 18000, kmSinceLastCharge: 148 }, atHome))]);
        const { p, get, state } = env;
        state.sandbox.scrollY = 700;
        p.showDetail(7);
        assert.strictEqual(state.sandbox.scrollY, 0);
        await flush();
        assert.ok(!/AC|charge\.type/.test(get('detailTitle').textContent) && get('detailTitle').textContent.includes('22:00'));
        const figures = () => get('chDetailFigures').innerHTML;
        const labels = [...figures().matchAll(/<span>([a-z_]+)<\/span>/g)].map(m => m[1]);
        assert.deepStrictEqual(labels, ['detail_cost', 'energy_added', 'duration', 'battery', 'range_added', 'avg_power', 'charger', 'detail_price']);
        assert.ok(figures().includes('<b><bdi>6.7 kW</bdi></b>') && figures().includes('<b><bdi>\u200e~232 km</bdi></b>') && figures().includes('charger_normal') && figures().includes('cs-location">Home'));
        assert.ok(get('chDetailUnder').innerHTML.includes('estimated'), 'the range is always an estimate');
        assert.ok(get('chDetailDelete').cls['ts-off'] && !get('chDetailUnder').innerHTML.includes('editCost'), 'nothing to write before the car gave the charge');
        // Curves: nothing claimed while they load, and a failure is not "none".
        assert.strictEqual(get('chDetailCurves').textContent, '');
        await answer(env, '/api/charging/7/samples', { success: true, samples: [] });
        assert.strictEqual(get('chDetailCurves').textContent, 'no_curves');
        await answer(env, '/api/charging/7', { success: true, session: row({ id: 7 }) });
        assert.ok(!get('chDetailDelete').cls['ts-off'] && get('chDetailUnder').innerHTML.includes('editCost') && get('chDetailUnder').innerHTML.includes('change_cost'));
        p.simpleMore();
        assert.ok(get('chargingDetail').cls['cs-more'] && get('chMoreBtn').attr['aria-expanded'] === 'true');
        p.showDetail(7);
        await flush();
        assert.ok(!get('chargingDetail').cls['cs-more'], '"More details" is closed on each open');
        p.hideDetail();
        assert.strictEqual(state.sandbox.scrollY, 700);
    }
    // ---- curves: a failed read, and a charge older than the car keeps them
    for (const [when, ok, note] of [[NOW - 61 * 86400000, true, 'curves_old'], [NOW, false, 'curves_failed']]) {
        const env = await loaded([row({ id: 7, startTime: when })]);
        env.p.showDetail(7);
        await answer(env, '/api/charging/7/samples', ok ? { success: true, samples: [] } : { success: false });
        assert.strictEqual(env.get('chDetailCurves').textContent, note);
    }
    // ---- how it ended: a known reason in words, never a raw code
    for (const [stopSource, shown] of [['edge-unplug', true], ['some-new-code', false], [undefined, false]]) {
        const { p, get, sandbox } = await loaded([row({ id: 7, stopSource })]);
        const t = sandbox.BYD.i18n.t;
        sandbox.BYD.i18n.t = (k, v) => (k === 'charge.stop_source_edge_unplug' ? 'Unplugged' : t(k, v));
        p.showDetail(7);
        await flush();
        const facts = get('chDetailFacts').innerHTML;
        assert.strictEqual(facts.includes('<bdi>Unplugged</bdi></b><span>ended'), shown);
        assert.ok(!facts.includes('some-new-code') && facts.includes('>ended<') === shown);
    }
    // ---- wrong and partial figures
    {
        const { p, get, state } = await loaded([row({ id: 7, energyAdded: 50, avgPower: 30, peakPower: 40, rangeGained: 300, electricityRate: 0.2, cost: 10, powerDataQuality: 'poisoned' }),
            row({ id: 8, energyAdded: 5, cost: 1, rangeGained: 30, energyIncomplete: true, electricityRate: 0.2 }),
            row({ id: 9, energyAdded: 5, cost: 1, energyIncomplete: true, electricityRate: 0.2, tariffId: 't1' })]);
        p.showDetail(7);
        await flush();
        const figures = get('chDetailFigures').innerHTML;
        ['energy_added', 'range_added', 'avg_power', 'detail_price'].forEach(k => assert.ok(!figures.includes('>' + k + '<'), 'no ' + k + ' from contradictory data'));
        assert.ok(figures.includes('€10.00') && !get('chDetailFacts').innerHTML.includes('peak'));
        assert.ok(get('detailQualityWarning').innerHTML.includes('wrong_figures') && !get('detailQualityWarning').innerHTML.includes('quality-info'));
        get('detailQualityWarning').innerHTML = get('detailTitle').textContent = '';
        state.language();
        assert.ok(get('detailQualityWarning').innerHTML.includes('wrong_figures') && get('detailTitle').textContent, 'said again in the new language');
        p.showDetail(8);
        await flush();
        assert.ok(get('chDetailFigures').innerHTML.includes('at_least(5.0) kWh') && get('chDetailFigures').innerHTML.includes('at_least(€1.00)'));
        assert.ok(get('chDetailUnder').innerHTML.includes('part_missing'));
        assert.ok(!get('chDetailFigures').innerHTML.includes('detail_price'), 'a price made from a part of the energy');
        p.showDetail(9);
        await flush();
        assert.ok(get('chDetailFigures').innerHTML.includes('€0.20'), 'the price of the place is known');
    }
    // ---- a failed or saved-copy read: the row's figures stay, nothing to change
    for (const copy of [false, true]) {
        const env = await loaded([row({ id: 7 })]);
        const { p, get } = env;
        p.showDetail(7);
        await answer(env, '/api/charging/7', copy ? { success: true, session: row({ id: 7 }) } : { success: false }, copy);
        assert.strictEqual(!get('chDetailFail').cls['ts-off'], !copy);
        assert.ok(get('chDetailFigures').innerHTML.includes('€5.00'));
        assert.ok(get('chDetailDelete').cls['ts-off'] && !get('chDetailUnder').innerHTML.includes('editCost'));
        // Retry, as the button does it: read again, the failure gone, the charge can be changed.
        if (!copy) {
            assert.ok(/id="chDetailFail"[\s\S]{0,200}onclick="CHARGING\.showDetail\(CHARGING\.currentSessionId\)"/.test(html));
            p.showDetail(p.currentSessionId);
            await answer(env, '/api/charging/7', { success: false });   // the curves of the first try
            await answer(env, '/api/charging/7', { success: true, session: row({ id: 7 }) });
            assert.ok(get('chDetailFail').cls['ts-off'] && !get('chDetailDelete').cls['ts-off']);
        }
        // The car answers again while the charge is open: read once more, then no longer.
        p.showDetail(7);
        await answer(env, '/api/charging/7/samples', { success: true, samples: [] });
        await answer(env, '/api/charging/7/samples', { success: true, samples: [] });
        await answer(env, '/api/charging/7', copy ? { success: true, session: row({ id: 7 }) } : { success: false }, copy);
        assert.ok(get('chDetailDelete').cls['ts-off']);
        const reads = () => env.state.requests.filter(r => /charging\/7$/.test(r.url)).length, before = reads();
        const tick = async (saved) => { p._loadCurrentLivePair(); await answer(env, '/api/charging/overview', { success: true, summary: summary(), sessions: [row({ id: 7 })] }, saved); };
        await tick();
        assert.strictEqual(reads(), before + 1);
        await answer(env, '/api/charging/7', { success: true, session: row({ id: 7 }) }, true);
        assert.ok(get('chDetailDelete').cls['ts-off'], 'a saved copy again: still nothing to change');
        await tick();
        await answer(env, '/api/charging/7', { success: true, session: row({ id: 7 }) });
        assert.ok(get('chDetailFail').cls['ts-off'] && !get('chDetailDelete').cls['ts-off'] && get('chDetailUnder').innerHTML.includes('editCost'));
        await tick(true);
        assert.ok(get('chDetailDelete').cls['ts-off'], 'the car is gone again');
        await tick();
        assert.strictEqual(reads(), before + 2, 'the car gave it: not read again');
        p.showDetail(99);
        await flush();
        assert.ok(get('chDetailCard').cls['ts-off'] && get('detailTitle').textContent === '', 'no figure of the charge before');
        assert.ok(get('chDetailFail').cls['ts-off'], 'nor its failure');
    }
    // ---- under way, from another month: the power is live, the charge is read again, nothing to change
    {
        const live = { charging: true, socPercent: 47, powerKw: 6.9, powerSource: 'measured', timeToFullMin: 380 };
        const open9 = row({ id: 9, inProgress: true, chargingNow: true, endTime: 0, energyAdded: 9.6, cost: 1.73, avgPower: 6.5, durationMinutes: 85 });
        const env = await loaded([], { summary: { live } });
        const { p, get, state } = env;
        await answer(env, 'days=0&limit=5', { success: true, sessions: [open9] });
        p.showDetail(9);
        await answer(env, '/api/charging/9', { success: true, session: open9 });
        await answer(env, '/api/charging/9/samples', { success: true, samples: [] });
        const figures = () => get('chDetailFigures').innerHTML;
        assert.ok(figures().includes('<b><bdi>6.9 kW</bdi></b><span>power_now') && figures().includes('time_so_far'));
        assert.ok(get('chDetailDelete').cls['ts-off'] && !get('chDetailUnder').innerHTML.includes('editCost'));
        assert.ok(get('chDetailFacts').innerHTML.includes('to_full'));
        assert.strictEqual(get('chDetailCurves').textContent, '', 'its curve is only not there yet');
        assert.ok(get('chPager').cls['is-none'], 'not in the month shown');
        p._loadCurrentLivePair();
        await answer(env, '/api/charging/overview', { success: true, summary: summary({ live: Object.assign({}, live, { powerKw: 3.2 }) }), sessions: [] });
        assert.ok(figures().includes('<b><bdi>3.2 kW</bdi></b>'), 'the power follows the car');
        // A power the car only assumes is not shown as live, nor one of a car that stopped charging.
        for (const [o, label] of [[{ powerSource: 'nominalPlaceholder' }, 'time_so_far'], [{ charging: false }, 'duration']]) {
            await answer(env, '/api/charging/9', { success: true, session: open9 });
            p._loadCurrentLivePair();
            await answer(env, '/api/charging/overview', { success: true, summary: summary({ live: Object.assign({}, live, o) }), sessions: [] });
            assert.ok(!figures().includes('power_now') && figures().includes('>' + label + '<'), label);
        }
        await answer(env, '/api/charging/9', { success: true, session: Object.assign({}, open9, { inProgress: false, endTime: NOW, cost: 2.5 }) });
        assert.ok(figures().includes('€2.50') && figures().includes('<b><bdi>6.5 kW</bdi></b><span>avg_power') && !get('chDetailDelete').cls['ts-off']);
        assert.strictEqual(get('chDetailCurves').textContent, '', 'nor said once it ended');
        assert.strictEqual(state.requests.filter(r => r.options.method === 'POST').length, 0);
    }
    // ---- cost and delete: the prefilled amount sends nothing, Cancel sends nothing
    {
        const env = await loaded([row({ id: 7, cost: 5.004 })]);
        const { p, get, state } = env;
        p.showDetail(7);
        await answer(env, '/api/charging/7', { success: true, session: row({ id: 7, cost: 5.004 }) });
        let asked, typed = '5.00';
        state.sandbox.BYD.utils.promptDialog = o => { asked = o; return Promise.resolve(typed); };
        await p.editCost();
        assert.deepStrictEqual([asked.title, asked.label, asked.value], ['pay_title', 'pay_label(€)', '5.00']);
        assert.strictEqual(posts(env).length, 0);
        typed = '6';
        await p.editCost();
        assert.strictEqual(posts(env)[0].options.body, '{"cost":6}');
        state.answer = false;
        p.deleteCurrent();
        await flush();
        assert.deepStrictEqual(state.asked, ['delete_title']);
        assert.strictEqual(posts(env).length, 1);
        state.answer = true;
        p.deleteCurrent();
        await flush();
        assert.strictEqual(posts(env)[1].url, '/api/charging/7/delete');
        assert.ok(get('chList').innerHTML.includes('data-id="7"'));
        await answer(env, '/api/charging/7/delete', { success: true });
        assert.ok(!get('chList').innerHTML.includes('data-id="7"'), 'gone at once');
    }
    // ---- every text the script asks for exists
    const code = web('shared/charging-simple.js') + web('shared/charging.js');
    const used = [...code.matchAll(/_cs\('([a-z_]+)'/g)].map(m => m[1])
        .concat([...(code + html).matchAll(/charge\.simple\.([a-z_]+)/g)].map(m => m[1]))
        .concat([...web('shared/charging-simple.js').matchAll(/'charge\.[a-z_]+': '([a-z_]+)'/g)].map(m => m[1]))
        .concat(['refresh_failed', 'load_failed', 'off_live', 'off', 'fault', 'full', 'plugged', 'range_left', 'range_left_electric', 'fast_charge', 'charge'])
        // The detail's captions and lines, named where they are drawn.
        .concat([...web('shared/charging-simple.js').matchAll(/(?:cell|line)\((?:now \? )?'([a-z_]+)'(?: : '([a-z_]+)')?/g)].flatMap(m => m.slice(1).filter(Boolean)))
        .concat(['charger_fast', 'charger_normal', 'add_cost', 'change_cost', 'curves_failed', 'curves_old', 'no_curves', 'time_so_far', 'duration'])
        .concat(['stop', 'clear', 'delete'].flatMap(k => [k + '_title', k + '_body', k + '_yes']));
    used.filter(k => !k.endsWith('_')).forEach(k => assert.ok(k in en, 'missing text charge.simple.' + k));
    // ---- a language not translated yet: one charge is still "1 charge"
    const fresh = open('simple');
    fresh.sandbox.BYD.i18n.plural = k => k;
    assert.deepStrictEqual([1, 2].map(n => fresh.p._simpleCount(n)), ['count.one(1)', 'count.other(2)']);
    // ---- the app's search lists settings by .setting-name[data-i18n]: classic keeps its own
    ['settings_auto_record', 'settings_rate', 'settings_dc_rate', 'tariff_label', 'tariff_ac_rate', 'tariff_dc_rate', 'tariff_radius', 'tariff_location'].forEach(k =>
        assert.ok(html.includes('<div class="setting-name rec-classic" data-i18n="charge.' + k + '"'), 'search: ' + k));
    // ---- and every element it writes to
    [...web('shared/charging-simple.js').matchAll(/(?:getElementById|_setText|_show)\('([A-Za-z]+)'/g)].forEach(m => assert.ok(html.includes('id="' + m[1] + '"') || m[1] === 'odAdvHere', 'missing #' + m[1]));
    console.log('charging simple: OK');
})().catch((e) => { console.error(e); process.exit(1); });
