'use strict';
// Run with: node app/src/test/js/trips_metrics_harness.js
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const source = fs.readFileSync(path.resolve(__dirname, '../../main/assets/web/shared/trips.js'), 'utf8');
const nodes = {};
const node = id => nodes[id] || (nodes[id] = { style: {}, textContent: '' });
const strokes = [];
const ctx = {
    scale(x, y) { assert.deepStrictEqual([x, y], [2, 2]); },
    beginPath() {}, arc(...args) { this.arcArgs = args; },
    stroke() { strokes.push([this.lineWidth, this.strokeStyle, this.arcArgs]); }
};
for (const id of ['scoreCircleCanvas', 'rangeCircleCanvas', 'costCircleCanvas', 'costCircleCanvasActive']) {
    node(id).getContext = () => ctx;
}
const tiers = ['poor', 'average', 'good', 'excellent'];
const pills = tiers.map(tier => {
    const classes = new Set(['t-' + tier]);
    return { classList: { add: x => classes.add(x), remove: x => classes.delete(x), contains: x => classes.has(x) } };
});
const pending = [];
const sandbox = {
    window: { devicePixelRatio: 2 }, AbortController, console,
    document: { getElementById: node, querySelectorAll: () => pills },
    BYD: { i18n: { t: (k, args) => args ? args.kwh : k }, units: { perDistLabel: () => '/km', distVal: x => x, per100Val: x => x, effVal: x => x,
        num: (v, d) => v.toFixed(d), money: (v, sym, d) => sym + v.toFixed(d) } },
    fetch: (url, options) => new Promise(resolve => pending.push({ url, options, resolve }))
};
vm.runInNewContext(source + '\n;this.page = TRIPS;', sandbox);
const page = sandbox.page;
const text = id => node('summary' + id).textContent;
const period = { tripCount: 2, totalDistanceKm: 100, totalDurationSeconds: 3600, avgScore: 80,
    totalEnergyKwh: 20, totalSocDelta: 25, totalCost: 8, totalLitres: page.LITRES_PER_GAL, anyPhev: true };
page.rangeFromMs = 1;
page.fuelUnit = 'gal';
page.trips = [{ distance_km: 100, duration_seconds: 3600, energy_used_kwh: 20, trip_cost: 8,
    soc_start: 80, soc_end: 55, is_phev: true, litres_used: page.LITRES_PER_GAL,
    anticipation_score: 80, smoothness_score: 80, speed_discipline_score: 80, efficiency_score: 80, consistency_score: 80 }, {}];
page.updatePeriodSummary();
const keys = ['Trips', 'Distance', 'Time', 'Efficiency', 'Energy', 'Consumption', 'Efficiency2', 'Cost', 'Fuel'];
const expected = [2, '100.0', '1.0', 80, '20.0', '20.0', '5.0', '$8.0', '1.0 gal'];
assert.deepStrictEqual(keys.map(text), expected);
page._applySummaryPayload({ period });
assert.deepStrictEqual(keys.map(text), expected);
assert.strictEqual(node('summaryFuelTile').style.display, '');
page.electricityRate = 0.5;
page._applySummaryPayload({ period: { ...period, totalCost: 0, anyPhev: false } });
assert.strictEqual(text('Cost'), '$10.0');
assert.strictEqual(node('summaryFuelTile').style.display, 'none');
page._applySummaryPayload({ period: { ...period, totalEnergyKwh: 0, totalCost: 0 } });
assert.strictEqual(text('Consumption'), '25.0%');
assert.strictEqual(text('Efficiency2'), '--');
page._applySummaryPayload({ period: { ...period, totalDistanceKm: 0.5 } });
assert.strictEqual(text('Consumption'), '--');
// a daemon that says which distance has an energy figure: the average covers only that
page._applySummaryPayload({ period: { ...period, consumptionKm: 60, consumptionKwh: 9 } });
assert.deepStrictEqual(['Energy', 'Consumption', 'Efficiency2'].map(text), ['20.0', '15.0', '6.7']);
// the cost-per-distance card divides the same two figures, not the loaded trips
assert.deepStrictEqual([node('costPerKmValue').textContent, node('costFormulaCapsule').textContent],
    ['$0.07', '0.150']);
// none known, or the battery ended fuller: no average, and no battery-% stand-in
for (const known of [{ consumptionKm: 0, consumptionKwh: 0 }, { consumptionKm: 60, consumptionKwh: -1 }]) {
    page._applySummaryPayload({ period: { ...period, ...known } });
    assert.deepStrictEqual(['Consumption', 'Efficiency2'].map(text), ['--', '--']);
    assert.strictEqual(node('costPerKmValue').textContent, '--');
}
page._periodTotals = null;
page.trips = [];
page.updatePeriodSummary();
assert.deepStrictEqual(keys.slice(0, 8).map(text), [0, '--', '--', '--', '--', '--', '--', '--']);
page.rangeFromMs = null;
page._applySummaryPayload({ summary: [] });
assert.deepStrictEqual(keys.slice(0, 8).map(text), [0, '0.0', '0.0', '--', '--', '--', '--', '--']);
page._applySummaryPayload({ summary: [{ trip_count: 12, total_distance_km: 30, total_duration_seconds: 7200 }] });
page.trips = [{ distanceKm: 5, energyUsedKwh: 1 }];
page.updatePeriodSummary();
assert.deepStrictEqual(keys.slice(0, 4).map(text), [12, '30.0', '2.0', 0]); // paginated fallback
for (const [score, tier, color] of [[0, 'poor', '#EF4444'], [39, 'poor', '#EF4444'],
    [40, 'average', '#F59E0B'], [59, 'average', '#F59E0B'], [60, 'good', '#00D4AA'],
    [79, 'good', '#00D4AA'], [80, 'excellent', '#22C55E'], [100, 'excellent', '#22C55E']]) {
    strokes.length = 0;
    page.renderScoreCircle(score);
    assert.deepStrictEqual(strokes.map(s => s[0]), [8, 16, 8]);
    assert.strictEqual(strokes[2][1], color);
    assert.strictEqual(strokes[2][2][4], -Math.PI / 2 + score / 100 * Math.PI * 2);
    assert.strictEqual(node('scoreCircleCanvas').width, 280);
    assert.strictEqual(node('scoreHeroLabel').className, 'score-hero-label ' + tier);
    assert.strictEqual(node('scoreTooltipDesc').textContent, 'trip.tier_desc.' + tier);
    assert.deepStrictEqual(tiers.filter((t, i) => pills[i].classList.contains('active')), [tier]);
}
strokes.length = 0;
page.renderCircleGauge('rangeCircleCanvas', 0, '#00D4AA');
assert.deepStrictEqual(strokes.map(s => s[0]), [8]);
strokes.length = 0;
page.renderCircleGauge('rangeCircleCanvas', 50, '#00D4AA');
assert.deepStrictEqual(strokes.map(s => s[0]), [8, 14, 8]);

(async () => {
    const older = page.loadSummary();
    const newer = page.loadSummaryRange(1, 2);
    assert.strictEqual(pending[0].url, '/api/trips/summary?days=7');
    assert.strictEqual(pending[1].url, '/api/trips/summary?from=1&to=2');
    assert.strictEqual(pending[0].options.signal.aborted, true);
    pending[1].resolve({ json: async () => ({ period }) });
    await newer;
    pending[0].resolve({ json: async () => ({ period: { ...period, tripCount: 99 } }) });
    await older;
    assert.strictEqual(text('Trips'), 2);
    assert.strictEqual(page._summaryAbortController, null);
    sandbox.AbortController = undefined;
    const openRange = page.loadSummaryRange(1, null);
    assert.strictEqual(pending[2].url, '/api/trips/summary?from=1');
    assert.strictEqual(pending[2].options, undefined);
    pending[2].resolve({ json: async () => ({ period }) });
    await openRange;
    console.log('trips_metrics_harness: summary, gauges and request ordering passed');
})().catch(error => { console.error(error); process.exitCode = 1; });
