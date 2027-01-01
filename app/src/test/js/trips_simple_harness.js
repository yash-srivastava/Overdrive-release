'use strict';

// Run with: node app/src/test/js/trips_simple_harness.js
// The new interface's Trips page: an average only when it is true, a cost that says what it leaves out, nothing in classic.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const web = p => fs.readFileSync(path.join(__dirname, '../../main/assets/web', p), 'utf8');
const src = web('shared/trips.js') + '\n' + web('shared/trips-simple.js') + '\n;this.page = TRIPS;';
const html = web('local/trips.html');
const en = JSON.parse(web('i18n/en.json')).trip.simple;

function el() {
    const cls = {}, attr = {};
    return { cls, attr, textContent: '', innerHTML: '', style: {}, disabled: false,
        classList: { toggle(c, v) { cls[c] = !!v; }, add(c) { cls[c] = true; }, remove(c) { cls[c] = false; }, contains: c => !!cls[c] },
        setAttribute(k, v) { attr[k] = v; }, getAttribute: k => attr[k] || '', querySelectorAll: () => [], querySelector: () => null, addEventListener() {}, after(...x) { this.next = x; }, scrolled: 0, scrollIntoView() { this.scrolled++; } };
}

function open(ui) {
    const els = {}, state = { ui: ui === undefined ? 'simple' : ui, asked: [] };
    const sandbox = {
        console, Promise, AbortController, setTimeout: () => 0, clearTimeout() {}, addEventListener() {}, L: {}, location: { hash: '#storage' }, fetch: async (u, o) => {
            state.asked.push(u);
            if (state.car && u === '/api/trips/config') return { json: async () => ({ config: Object.assign({}, state.car) }) };
            if (state.similar && u.endsWith('/similar')) return { json: async () => ({ success: true, count: state.similar.length, similar: state.similar, stats: { avgCost: 1, avgDurationSeconds: 1800 } }) };
            if (o && o.method === 'DELETE') return { json: async () => ({ success: state.deleted }) };
            throw new TypeError('offline');
        },
        document: { documentElement: { hasAttribute: () => !!state.ui, getAttribute: () => state.ui }, getElementById: id => (els[id] = els[id] || el()), querySelectorAll: () => [], querySelector: s => (els[s] = els[s] || el()) },
        BYD: { i18n: { t: (k, v) => k.replace('trip.simple.', '') + (v ? ' ' + Object.values(v).join(' ') : ''), plural: (k, n) => k + ' ' + n, getLang: () => 'en' },
            clock: { time: () => '10:00', options: o => o },
            units: { mode: 'km', speedVal: v => v, speedLabel: () => 'km/h', distLabel: () => 'km', effVal: v => v, efficiencyLabel: () => 'km/kWh', num: (v, d) => Number(v).toFixed(d || 0), dist: (v, d) => v.toFixed(d || 0) + ' km', distVal: v => v, per100Val: v => v, consumptionLabel: () => 'kWh/100km', minuteSuffix: () => ' min', money: (v, s, d) => s + v.toFixed(d) } }
    };
    sandbox.window = sandbox;
    vm.runInNewContext(src, sandbox, { filename: 'trips.js' });
    const p = sandbox.page;
    Object.assign(p, { currency: '€', electricityRate: 0.25, _configLoaded: true, _hydrated: true, tripsEnabled: true, trips: [], esc: String });
    return { p, els, state, sandbox };
}

const trip = o => Object.assign({ id: 1, startTime: Date.UTC(2026, 11, 28, 9), distanceKm: 20, durationSeconds: 1800, kwhStart: 50, kwhEnd: 46.6, signedEnergyKwh: 3.4, energyUsedKwh: 3.4,
    socStart: 72, socEnd: 68, engineRan: false, isPhev: false, tripCost: 0.85, electricCost: 0.85, fuelCost: 0, litresUsed: 0, currency: '€' }, o);
const plain = v => (v ? Array.from(v) : v);

const { p, els, state } = open();
// ---- consumption
assert.deepStrictEqual(plain(p.simpleEnergy(trip())), ['17.0', 'kWh/100km', 'consumption']);
assert.strictEqual(plain(p.simpleEnergy(trip({ distanceKm: 3 })))[2], 'electricity', 'too short for an average');
assert.strictEqual(plain(p.simpleEnergy(trip({ engineRan: true, isPhev: true })))[2], 'electricity', 'the engine drove part of it');
assert.strictEqual(plain(p.simpleEnergy(trip({ engineRan: undefined, isPhev: true })))[2], 'electricity', 'a hybrid on an older daemon: unknown');
assert.strictEqual(plain(p.simpleEnergy(trip({ engineRan: undefined })))[2], 'consumption', 'an electric car on an older daemon');
assert.deepStrictEqual(plain(p.simpleEnergy(trip({ signedEnergyKwh: -0.6, energyUsedKwh: 0 }))), ['0.6', 'kWh', 'recovered']);
assert.strictEqual(plain(p.simpleEnergy(trip({ signedEnergyKwh: -0.6, engineRan: true, isPhev: true })))[2], 'gained');
assert.strictEqual(p.simpleEnergy(trip({ kwhStart: 0, kwhEnd: 0, signedEnergyKwh: 0, energyUsedKwh: 0 })), null, 'not recorded is not zero');
// ---- map: the server's list says nothing about the route file, so it is asked for
p._simpleMap(trip());
assert.ok(state.asked.includes('/api/trips/1/gps?points=400'));
// ---- cost
assert.deepStrictEqual(plain(p.simpleCost(trip())), ['€0.85', 'cost']);
assert.strictEqual(plain(p.simpleCost(trip({ engineRan: true, isPhev: true })))[1], 'cost_no_petrol');
assert.strictEqual(plain(p.simpleCost(trip({ engineRan: true, isPhev: true, fuelCost: 0.85, electricCost: 0 })))[1], 'cost_no_electricity');
assert.strictEqual(plain(p.simpleCost(trip({ engineRan: undefined, isPhev: true })))[1], 'cost_partial', 'engine use unknown: petrol may be missing');
assert.strictEqual(plain(p.simpleCost(trip({ tripCost: 0, currency: '$' })))[0], '€0.85', "recorded before a rate: today's rate, in today's currency");
assert.strictEqual(p.simpleCost(trip({ tripCost: 0, engineRan: true, isPhev: true })), null, 'electricity alone is not the cost of a petrol trip');
// ---- period
const totals = o => { p._periodTotals = Object.assign({ tripCount: 10, totalDistanceKm: 121, totalEnergyKwh: 20.9, totalCost: 5.2, totalLitres: 0, anyPhev: false, consumptionKm: 100, consumptionKwh: 17, fuelKm: 0, pricedTrips: 10 }, o); p.renderSimple(); return els.tsTotals.innerHTML; };
assert.ok(totals().includes('17.0 <small>kWh/100km'), 'average over the known part only');
assert.ok(!totals({ consumptionKm: undefined, consumptionKwh: undefined }).includes('kWh/100km'), 'older daemon: no average rather than a wrong one');
assert.ok(totals({ anyPhev: true }).includes('average_electric'));
assert.ok(totals({ pricedTrips: 9 }).includes('cost_some 9 10'));
assert.ok(totals({ totalLitres: 5, anyPhev: true }).includes('cost_no_petrol'));
assert.ok(totals({ totalLitres: 5, totalFuelCost: 5.2, anyPhev: true }).includes('cost_no_electricity'));
assert.ok(totals({ totalLitres: 5, totalFuelCost: 3, anyPhev: true }).includes('<span>cost</span>'));
assert.ok(totals({ partlyPricedTrips: 2, anyPhev: true }).includes('cost_no_petrol'), 'the engine ran but its litres were not measured');
assert.ok(totals({ totalLitres: 5, totalFuelCost: 3, partlyPricedTrips: 2, anyPhev: true }).includes('cost_partial'));
assert.ok(totals({ pricedTrips: 9, totalLitres: 5, anyPhev: true }).includes('cost_partial'), 'petrol and one trip missing');
assert.ok(totals({ costCurrency: 'kr' }).includes('kr5.20'), 'old trips in another currency keep it');
assert.ok(!totals({ mixedCurrencies: true }).includes('€'), 'two currencies have no sum');
p.electricityRate = 0;
assert.ok(totals({ totalCost: 0 }).includes('add_rate'));
p._configLoaded = false;
assert.ok(!totals({ totalCost: 0 }).includes('add_rate'), 'rate not read yet: do not say it is missing');
assert.strictEqual(els['.ts-settings'].cls['ts-off'], true, 'settings not read are not shown');
Object.assign(p, { _configLoaded: true, electricityRate: 0.25 });
// ---- list and last trip
p.trips = [trip({ id: 7 }), trip({ id: 6 })];
p.renderSimple();
assert.ok(els.tsLast.cls['is-shown'] && !els.tsList.innerHTML.includes('data-trip="7"') && els.tsList.innerHTML.includes('data-trip="6"'), 'the last trip is not repeated below');
p.trips = [trip({ id: 7 }), trip({ id: 6, engineRan: true, isPhev: true })];
p.renderSimple();
assert.ok(els.tsList.innerHTML.includes('€0.85 <small>plus_petrol</small>'), 'a row says what its cost leaves out');
p.trips = [trip({ id: 7 }), trip({ id: 6 })];
p._liveTripShown = true;
p.renderSimple();
assert.ok(!els.tsLast.cls['is-shown'] && els.tsList.innerHTML.includes('data-trip="7"'), 'while driving the live card leads');
p._liveTripShown = false;
p._tripJustEnded = true;
p.renderSimple();
assert.ok(!els.tsLast.cls['is-shown'], 'the trip that just ended is not in the list yet: the one before it is not the last');
p._tripJustEnded = false;
p.rangeFromMs = 1;
p.renderSimple();
assert.ok(!els.tsLast.cls['is-shown'], 'the newest trip of a picked range is not the last trip');
p.rangeFromMs = null;
p.trips = [];
p.renderSimple();
assert.ok(els.tsList.innerHTML.includes('none') && !els.tsNote.cls['is-shown']);
p._listFailed = true;
p.renderSimple();
assert.ok(els.tsNote.cls['is-shown'] && els.tsNoteText.textContent === 'load_failed' && !els.tsList.innerHTML.includes('none'), 'a failed read is not an empty period');
p.tripsEnabled = false;
p.renderSimple();
assert.strictEqual(els.tsNoteText.textContent, 'off', 'off since the car started, the server has no trip to give: retrying would not help');
p._listFailed = false;
p.renderSimple();
assert.strictEqual(els.tsNoteText.textContent, 'off');
p._configLoaded = false;
p.renderSimple();
assert.ok(!els.tsNote.cls['is-shown'], 'unknown is not off');
// ---- one trip
const stats = t => { p.simpleDetail(t); return els.tsStats.innerHTML; };
assert.ok(stats(trip()).includes('17.0 <small>kWh/100km') && els.tsStats.innerHTML.includes('3.4 <small>kWh</small>'), 'the average and the energy it comes from');
assert.strictEqual(els.tsUsual.textContent, '');
stats(trip({ kwhStart: 0, kwhEnd: 0, signedEnergyKwh: 0, energyUsedKwh: 0, tripCost: 0, extTempC: 0 }));
assert.strictEqual(els.tsUsual.textContent, 'not_recorded');
assert.ok(!els.tsFacts.innerHTML.includes('outside'), '0 degrees is also "not read"');
const usual = (t, others) => { p.simpleDetail(t); p._simpleUsual(t, others); return els.tsUsual.textContent; };
const four = trip({ energyUsedKwh: 4 });
assert.strictEqual(usual(trip({ energyUsedKwh: 3 }), [four, four]), 'trip.route_compare.less_energy 25');
assert.ok(els.tsUsual.cls['is-better']);
assert.strictEqual(usual(trip({ energyUsedKwh: 5 }), [four, four]), 'trip.route_compare.more_energy 25');
assert.strictEqual(usual(four, [four, four]), 'trip.route_compare.same_energy 0');
assert.strictEqual(usual(four, [trip()]), '', 'one earlier trip is not a habit');
const loop = trip({ energyUsedKwh: 1.5, distanceKm: 10 });
assert.strictEqual(usual(four, [four, four, loop, loop]), 'trip.route_compare.same_energy 0', 'another distance between the same places');
assert.strictEqual(usual(four, [trip({ engineRan: true }), trip({ engineRan: true })]), '', 'petrol trips do not compare');
const short = trip({ energyUsedKwh: 1.2, distanceKm: 3 });
assert.strictEqual(usual(short, [trip({ energyUsedKwh: 0.6, distanceKm: 3 }), trip({ energyUsedKwh: 0.6, distanceKm: 3 })]), '', "too short: the battery's step is not a habit");
stats(trip({ odometerStartKm: 17970, odometerEndKm: 17973.9 }));
assert.ok(els.tsFacts.innerHTML.includes('17973.9'));
p.simpleDetail(null, true);
assert.ok(els.tsUsual.textContent === 'trip_failed' && els.tsStats.innerHTML === '' && els.tsMore.cls['ts-off']);
// ---- range: a hybrid's is with its petrol
p._lastRangePayload = { range: { predictedRangeKm: 25 }, totalRangeKm: 625 };
p.renderSimple();
assert.strictEqual(els.tsRange.textContent, '625 km');
assert.ok(els.tsRangeHint.cls['ts-off'], "the petrol part is the car's figure, not from the driver's trips");
// ---- the live poll redraws only when a trip starts or ends; a redraw keeps what did not change
let drawn = 0;
p._drawSimple = () => { drawn++; };
p.renderCurrentTrip(null);
p.renderCurrentTrip(trip({ whPerKm: 160, socNow: 70 }));
p.renderCurrentTrip(trip({ whPerKm: 161, socNow: 70 }));
assert.strictEqual(drawn, 1);
els.tsTotals.innerHTML = 'kept';
p.renderSimple();
assert.strictEqual(els.tsTotals.innerHTML, 'kept');
// ---- saving
(async () => {
    const s = open(), sent = [];
    const answer = v => { s.p._postJson = async (u, b) => { sent.push(b); return v; }; };
    Object.assign(s.p, { _toastSaveFailed() {}, _configBlocked: () => false, fuelUnit: 'L' });
    s.p._reloadTripsAfterRepricing = s.p.updateCurrencyIcons = s.p.updatePeriodSummary = s.p.updateCostHero = s.p.loadFuelFills = s.p.renderTripList = s.p.loadConfig = () => {};
    s.p.renderSimple();
    Object.assign(s.els, { rateInput: { value: '0.4' }, currencySelect: { value: '$' }, tankCapacityInput: { value: '' }, fuelPriceInput: { value: '' } });
    answer(false);
    assert.strictEqual(await s.p.saveCostConfig(), false);
    assert.ok(s.p.electricityRate === 0.25 && s.p.currency === '€', 'a rate that was not saved prices nothing');
    answer(true);
    await s.p.saveCostConfig();
    assert.ok(s.p.electricityRate === 0.4 && s.p.currency === '$');
    s.p.tripsEnabled = false;
    s.p.renderSimple();
    s.els.tripsEnabled.checked = true;
    let reply;
    s.p._refreshAfterReconnect = () => { refreshed++; };
    let refreshed = 0;
    s.p._postJson = () => new Promise(r => { reply = r; });
    const change = s.p.toggleEnabled();
    await Promise.resolve();
    assert.strictEqual(s.els.tsNoteBtn.disabled, true, 'no second change while the first is on its way');
    const tapped = s.p.tripsEnabled;
    s.p.updateDistanceUnitButtons = () => {};
    s.p._applyConfigPayload({ config: { enabled: !tapped } });
    assert.strictEqual(s.p.tripsEnabled, tapped, 'an older read does not put the switch back');
    reply(false);
    await change;
    await Promise.resolve();
    assert.ok(s.p.tripsEnabled === false && s.els.tsNote.cls['is-shown'] && !s.els.tsNoteBtn.disabled);
    s.els.tripsEnabled.checked = s.p._listFailed = true;
    answer(true);
    await s.p.toggleEnabled();
    assert.strictEqual(refreshed, 1, 'turned on: the trips that could not be read are read');
    // A link to the settings: scrolled to once, after they are read.
    const l = open();
    Object.assign(l.p, { _hydrated: false, _configLoaded: false });
    l.p.renderSimple();
    assert.strictEqual(l.els['.ts-settings'].scrolled, 0);
    Object.assign(l.p, { _hydrated: true, _configLoaded: true });
    l.p.renderSimple();
    l.p.renderSimple();
    assert.strictEqual(l.els['.ts-settings'].scrolled, 1);
    // ---- Apply sends only what the driver edited: the rest may have changed on Charging meanwhile
    const e = open(), posts = [], L = e.p.LITRES_PER_GAL;
    const car = e.state.car = { electricityRate: 0.25, currency: '€', tankCapacityL: 50, fuelPricePerL: 1.859, fuelUnit: 'gal' };
    e.p.applyPhevVisibility = e.p.applyRateSourceNote = e.p.updateDistanceUnitButtons = e.p.renderFuelFills = e.p.showApplyNeeded =
        e.p.updatePeriodSummary = e.p.updateCostHero = e.p.updateCurrencyIcons = e.p.loadFuelFills = e.p._reloadTripsAfterRepricing = () => {};
    e.p._postJson = async (u, b) => { posts.push(JSON.stringify(b)); Object.assign(car, b); return true; };
    const apply = async () => { posts.length = 0; assert.strictEqual(await e.p.saveCostConfig(), true); return posts.join(); };
    await e.p.loadConfig();
    const input = id => e.els[id];
    assert.strictEqual(await apply(), '', 'gallons are shown rounded: an untouched field is not an edit');
    Object.assign(car, { electricityRate: 0.4, currency: '$' });
    input('tankCapacityInput').value = '14';
    assert.strictEqual(await apply(), JSON.stringify({ tankCapacityL: 14 * L }));
    assert.deepStrictEqual([e.p.electricityRate, e.p.currency, input('rateInput').value, input('currencySelect').value], [0.4, '$', '0.4', '$'], "then shows the car's state");
    input('rateInput').value = '0.5';
    assert.strictEqual(await apply(), '{"electricityRate":0.5}');
    input('fuelPriceInput').value = '';
    assert.strictEqual(await apply(), '{"fuelPricePerL":0}', 'emptied still clears');
    car.electricityRate = 0;
    await apply();
    assert.strictEqual(input('rateInput').value, '', 'cleared elsewhere: the old rate does not stay in its field');
    assert.strictEqual(await apply(), '', 'and is not written back');
    e.p.setFuelUnit('L');
    assert.strictEqual(await apply(), '{"fuelUnit":"L"}');
    car.currency = '';
    await e.p.loadConfig();
    assert.strictEqual(await apply(), '', 'no currency yet, and nothing edited');
    input('rateInput').value = '0.6';
    assert.strictEqual(await apply(), '{"electricityRate":0.6}', 'a currency nobody picked is not written: Charging may have set one');
    input('rateInput').value = '0.3';
    e.p._postJson = async (u, b) => { Object.assign(car, b); input('tankCapacityInput').value = '70'; return true; };
    await e.p.saveCostConfig();
    assert.strictEqual(input('tankCapacityInput').value, '70', 'typed while saving: kept');
    e.p._postJson = async (u, b) => { Object.assign(car, b); e.p.setFuelUnit('gal'); return true; };
    await e.p.saveCostConfig();
    assert.deepStrictEqual([e.p.fuelUnit, input('tankCapacityInput').value, car.tankCapacityL], ['L', '70.0', 70], 'a unit tapped while saving does not relabel litres');
    e.p.setFuelUnit('gal');
    assert.strictEqual(e.p.fuelUnit, 'gal', 'and works again after');
    e.p.setFuelUnit('L');
    input('tankCapacityInput').value = '60';
    e.p._postJson = async () => null;
    assert.strictEqual(await e.p.saveCostConfig(), false);
    assert.strictEqual(input('tankCapacityInput').value, '60');
    console.log('trips simple: OK');
    // ---- one trip: every way to another trip closes its details, not only Back
    const d = open(), box = d.els.tripDetail = el();
    d.p.simpleMore(true);
    assert.ok(box.cls['ts-more-open']);
    let request = d.p._beginDetailRequest(2);
    assert.ok(!box.cls['ts-more-open'] && d.els.tsMoreBtn.attr['aria-expanded'] === 'false');
    // ---- the route card and the line say the same thing, by the same rule
    const card = async (t, similar) => {
        d.state.similar = similar;
        request = d.p._beginDetailRequest(t.id);
        d.p.simpleDetail(t);
        await d.p.loadRouteComparison(t, request);
        return [d.els.tsUsual.textContent, d.els.routeComparisonContent.innerHTML];
    };
    const here = o => trip(Object.assign({ startLat: 48, energyUsedKwh: 4 }, o));
    const average = html => html.split('rc-col is-avg')[1].split('</div></div>')[0];
    let [text, route] = await card(here({ energyUsedKwh: 3 }), [here(), here(), here({ distanceKm: 60, energyUsedKwh: 1 })]);
    assert.strictEqual(text, 'trip.route_compare.less_energy 25');
    assert.ok(route.includes('rc-banner is-better') && route.includes(text) && average(route).includes('4.0 kWh'), 'same sentence, and the average it comes from');
    [text, route] = await card(here(), [here({ isPhev: true, engineRan: true }), here()]);
    assert.ok(text === '' && route && !route.includes('rc-banner'), 'one comparable trip: neither says "usual"');
    d.state.ui = null;
    [text, route] = await card(here({ energyUsedKwh: 3 }), [here()]);
    assert.ok(text === '' && route.includes('rc-banner is-better') && average(route).includes('4.0 kWh'), 'classic keeps its own rule');
    d.p.simpleDetail(null, true);
    assert.ok(d.els.tsMore.cls['ts-off'] && d.els.tsUsual.textContent === 'trip_failed', 'not read in classic: still said after turning the new interface on');
    d.state.ui = 'simple';
    // ---- Tab follows what is seen: the page itself is reordered, and put back
    d.p._simpleOrder();
    assert.deepStrictEqual(d.els.tsMore.next, [d.els.detailRecoveredBanner, d.els.timelineSliderCard]);
    d.state.ui = 'advanced';
    d.p._simpleOrder();
    assert.deepStrictEqual(d.els.detailSummary.next, [d.els.detailRecoveredBanner, d.els.timelineSliderCard]);
    // ---- a trip that was deleted is never reported as not deleted
    const said = [];
    d.sandbox.confirm = () => true;
    d.sandbox.BYD.utils = { toast: t => said.push(t) };
    d.p.renderTripList = () => { throw new Error('drawing'); };
    d.state.deleted = true;
    await d.p.deleteTrip(1);
    assert.deepStrictEqual(said, []);
    d.state.deleted = false;
    await d.p.deleteTrip(1);
    assert.deepStrictEqual(said, ['trip.delete_failed']);
})().catch(e => { console.error(e); process.exit(1); });
// ---- classic
const old = open(null);
old.p.trips = [trip()];
old.p._drawSimple();
old.p.renderSimple();
assert.ok(!old.p._simpleQueued && !old.els.tsLast, 'nothing runs in classic');
// ---- every text and every element the code names exists
const js = web('shared/trips-simple.js');
const used = new Set([...js.matchAll(/_ts\('([a-z_]+)'/g), ...js.matchAll(/ add\(.*, '([a-z_]+)'\);/g), ...js.matchAll(/'(recovered|gained|consumption|electricity|cost\w*|average\w*|load_failed|off)'/g)].map(m => m[1]));
[...js.matchAll(/trip\.simple\.([a-z_]+)/g), ...html.matchAll(/trip\.simple\.([a-z_]+)/g)].forEach(m => used.add(m[1]));
used.forEach(k => assert.ok(en[k], 'en.json trip.simple.' + k));
Object.keys(en).forEach(k => assert.ok(used.has(k), 'unused text trip.simple.' + k));
[...js.matchAll(/(?:getElementById|setEl)\('(ts\w+)'(?! \+)/g)].forEach(m => assert.ok(html.includes('id="' + m[1] + '"') || m[1] === 'tsDays', m[1]));
