// Run with: node app/src/test/js/performance_chart_render_harness.js
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const source = fs.readFileSync(path.resolve(__dirname,
    '../../main/assets/web/shared/performance.js'), 'utf8');
const BYD = { i18n: { t: key => key } };
vm.runInNewContext(source, { BYD, window: { BYD } });
const perf = BYD.performance;

// A full refresh uses the same series, colors and labels regardless of hover.
const expected = [
    ['cpu', [[perf.history.cpuSystem, perf.colors.system, 'performance.legend_system'],
        [perf.history.cpuApp, perf.colors.app, 'performance.legend_app']]],
    ['mem', [[perf.history.memSystem, perf.colors.system, 'performance.legend_system'],
        [perf.history.memApp, perf.colors.app, 'performance.legend_app']]],
    ['gpu', [[perf.history.gpu, perf.colors.gpu, 'performance.card_gpu']]]
];
const realRenderChart = perf.renderChart;
for (const [type] of expected) perf.charts[type] = { type };
for (const hovered of [null, 'cpu', 'mem', 'gpu', 'soc']) {
    const calls = [];
    perf.tooltip.chartId = hovered;
    perf.renderChart = (chart, series) => calls.push([chart.type,
        Array.from(series, s => [s.data, s.color, s.label])]);
    perf.renderAllCharts();
    assert.deepStrictEqual(calls, expected);
}
perf.renderChart = realRenderChart;

// Capture actual rendering calls rather than a copy of the shared helper.
function canvas(type, width, height) {
    const lines = [], labels = [];
    const ctx = {
        clearRect() {}, beginPath() {}, stroke() {},
        moveTo(x, y) { lines.push(['from', x, y]); },
        lineTo(x, y) { lines.push(['to', x, y]); },
        fillText(text, x, y) { labels.push([text, x, y, this.textAlign]); }
    };
    return { chart: { ctx, type, width, height }, lines, labels };
}
function assertGrid(record, left, right, top, step) {
    const lines = [], labels = [];
    for (let i = 0; i <= 4; i++) {
        const y = top + i * step;
        lines.push(['from', left, y], ['to', right, y]);
        labels.push([(100 - i * 25) + '%', left - 8, y + 3, 'right']);
    }
    assert.deepStrictEqual(record.lines, lines);
    assert.deepStrictEqual(record.labels.slice(0, 5), labels);
}
const live = canvas('cpu', 300, 115);
perf.tooltip.visible = true;
perf.tooltip.chartId = 'cpu';
let tooltips = 0;
perf.drawCrosshairAndTooltip = () => { tooltips++; };
perf.renderChart(live.chart, []);
assertGrid(live, 40, 290, 10, 20);
assert.strictEqual(tooltips, 1);

const soc = canvas('soc', 300, 125);
perf.charts.soc = soc.chart;
perf.socData.history = [{ t: 100, soc: 30 }, { t: 200, soc: 40 }];
perf.getTimeLabels = () => [];
perf.drawChargingRegions = () => {};
perf.drawSocLine = () => {};
perf.renderSocChart();
assertGrid(soc, 45, 285, 15, 20);
assert.strictEqual(tooltips, 1);
console.log('Performance chart rendering contract passed');

// Fixed clock and actual battery render/hover methods: the voltage and thermal
// windows differ, and the older samples must not affect the selected index.
const hour = 3600000;
const now = 20 * hour;
class FixedDate extends Date { static now() { return now; } }
const batteryBYD = { i18n: { t: (key, args) => args ? `${key}:${args.value}` : key } };
vm.runInNewContext(source, { BYD: batteryBYD, window: { BYD: batteryBYD }, Date: FixedDate });
const battery = batteryBYD.performance;
const calls = [];
const ctx = {
    clearRect() {}, beginPath() {}, stroke() {}, fill() {}, closePath() {},
    moveTo(x, y) { calls.push(['move', x, y]); },
    lineTo(x, y) { calls.push(['line', x, y]); },
    quadraticCurveTo() {},
    arc(x, y, r) { calls.push(['arc', x, y, r]); },
    setLineDash(dash) { calls.push(['dash', ...dash]); },
    fillRect(x, y, w, h) { calls.push(['region', x, y, w, h]); },
    fillText(text, x, y) { calls.push(['text', text, x, y, this.fillStyle]); }
};
battery._prepareBatteryChart = type => ({ ctx, type, width: 300, height: 150 });
battery.getTimeLabels = () => [];
battery._historyTimeLabel = () => 'time';
battery.batteryTimeRange = 1;
battery.healthTimeRange = 3;
battery.batteryHealthData = {
    voltageHistory: [
        { t: now - 2 * hour, voltage: 30 },
        { t: now - hour / 2, voltage: 11.2, charging: true },
        { t: now, voltage: 12.8 }
    ],
    thermalHistory: [
        { t: now - 4 * hour, high: 100, low: -100, avg: 0 },
        { t: now - 2 * hour, high: 25, low: 0, avg: null, charging: true },
        { t: now - hour / 2, high: 30, low: 10, avg: 20 },
        { t: now, high: 35, low: 15, avg: 25 }
    ]
};
function hover(type, x) {
    calls.length = 0;
    battery.handleChartHover(type, x, 50, 300, 150);
    return calls.filter(c => c[0] === 'text').map(c => c[1]);
}
let labels = hover('voltage', 50);
assert.strictEqual(battery.tooltip.dataIndex, 0);
assert(labels.includes('11.20V') && labels.includes('performance.status_low_voltage'));
assert(labels.includes('performance.status_charging'));
assert(!labels.includes('30.0V'));
assert(calls.some(c => c[0] === 'arc' && c[1] === 50 && c[3] === 7));
assert(calls.some(c => c[0] === 'region' && c[1] === 50 && c[3] === 230));
labels = hover('voltage', 280);
assert.strictEqual(battery.tooltip.dataIndex, 1);
assert(labels.includes('12.80V') && labels.includes('performance.status_normal'));
assert(!labels.includes('performance.status_charging'));
labels = hover('thermal', 50);
assert.strictEqual(battery.tooltip.dataIndex, 0);
assert(labels.includes('performance.tooltip_temp_hi:25.0'));
assert(labels.includes('performance.tooltip_temp_lo:0.0'));
assert(!labels.some(s => s.startsWith('performance.tooltip_temp_avg')));
assert.strictEqual(calls.filter(c => c[0] === 'arc' && c[3] === 5).length, 2);
assert(!labels.includes('100°C'));
labels = hover('thermal', 280);
assert.strictEqual(battery.tooltip.dataIndex, 2);
assert(labels.includes('performance.tooltip_temp_avg:25.0'));
assert.strictEqual(calls.filter(c => c[0] === 'arc' && c[3] === 5).length, 3);
hover('thermal', 49);
assert.strictEqual(battery.tooltip.visible, false);
// Equal timestamps must still produce finite drawing coordinates.
for (const type of ['voltage', 'thermal']) {
    const history = battery.batteryHealthData[type + 'History'];
    history.forEach(p => { p.t = now; });
    hover(type, 50);
    assert(calls.length > 0);
    assert(calls.every(c => c.every(v => typeof v !== 'number' || Number.isFinite(v))));
}
console.log('Battery chart rendering and hover contracts passed');

// Burst input should do one layout read and redraw per animation frame, using
// the latest pointer location. Touch completion flushes the final position.
const frames = new Map(), timers = new Map();
let nextId = 0;
const interactionBYD = { i18n: { t: key => key } };
vm.runInNewContext(source, {
    BYD: interactionBYD, window: { BYD: interactionBYD },
    requestAnimationFrame(fn) { const id = ++nextId; frames.set(id, fn); return id; },
    cancelAnimationFrame(id) { frames.delete(id); },
    setTimeout(fn) { const id = ++nextId; timers.set(id, fn); return id; },
    clearTimeout(id) { timers.delete(id); }
});
const interaction = interactionBYD.performance;
const listeners = {};
let reads = 0;
const inputCanvas = {
    addEventListener(name, fn) { listeners[name] = fn; },
    getBoundingClientRect() { reads++; return { left: 10, top: 20, width: 300, height: 150 }; }
};
interaction.history.cpuSystem = Array.from({ length: 60 }, (_, i) => i);
interaction.history.cpuApp = interaction.history.cpuSystem.slice();
const renders = [];
interaction.renderChartByType = type => renders.push([type, interaction.tooltip.visible, interaction.tooltip.dataIndex]);
interaction.setupChartInteraction(inputCanvas, 'cpu');
function paint() {
    for (const [id, fn] of Array.from(frames)) {
        if (frames.delete(id)) fn();
    }
}
for (let i = 0; i < 60; i++) {
    for (let j = 0; j < 10; j++) listeners.mousemove({ clientX: 50 + j * 20, clientY: 70 });
    paint();
    assert.strictEqual(interaction.tooltip.dataIndex, Math.round(180 / 250 * 59));
}
assert.strictEqual(reads, 60);
assert.strictEqual(renders.length, 60);
console.log('Hover burst: 600 moves, 60 layout reads, 60 redraws');
listeners.mousemove({ clientX: 100, clientY: 70 });
listeners.mouseleave();
paint();
assert.strictEqual(interaction.tooltip.visible, false);
assert.strictEqual(renders.length, 61);
assert.strictEqual(reads, 60);

let prevented = 0;
const touch = x => ({ touches: [{ clientX: x, clientY: 70 }],
    preventDefault() { prevented++; } });
listeners.touchstart(touch(50));
listeners.touchmove(touch(180));
listeners.touchmove(touch(300));
listeners.touchend();
assert.strictEqual(prevented, 3);
assert.strictEqual(interaction.tooltip.dataIndex, 59);
assert.strictEqual(frames.size, 0);
assert.strictEqual(timers.size, 1);
listeners.touchstart(touch(100));
assert.strictEqual(timers.size, 0, 'new gesture cancels previous hide');
listeners.touchmove(touch(200));
listeners.touchcancel();
paint();
assert.strictEqual(interaction.tooltip.visible, false);
assert.strictEqual(frames.size, 0);
listeners.touchstart(touch(100));
listeners.touchend();
for (const [id, fn] of Array.from(timers)) {
    if (timers.delete(id)) fn();
}
assert.strictEqual(interaction.tooltip.visible, false);
console.log('Hover touch completion, cancellation and delayed hide contracts passed');
