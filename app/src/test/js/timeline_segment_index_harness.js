// Run with Node.js; compare indexed lookups with the original linear path.
'use strict';
const assert = require('node:assert/strict');
const { performance } = require('node:perf_hooks');
require('../../main/assets/web/shared/timeline-player.js');
const t = globalThis.BYD.tlplayer._internals;

function clip(id, start, end, type = 'normal', extra = {}) {
    return { id, fp: '1', start, end, type, ...extra };
}

function check(segs, walls, blocked) {
    segs.sort((a, b) => a.start - b.start);
    const ends = t.segmentEndMax(segs);
    for (const w of walls) {
        for (const [fn, args] of [
            [t.sourcesAt, [segs, w, blocked]],
            [t.landing, [w, segs, blocked]],
            [t.nextPlayableStart, [segs, w, blocked]],
            [t.hasFootage, [segs, w, w + 5000, blocked]],
            [t.frameTarget, [null, null, segs, w]]
        ]) {
            assert.deepEqual(fn(...args, ends), fn(...args), `${fn.name} at ${w}`);
        }
    }
}

const clips = [
    clip('long', 0, 30000), clip('short', 1000, 2000),
    clip('oem', 3000, 7000, 'oemDashcam'),
    clip('blocked', 31000, 35000), clip('offline', 32000, 50000, 'normal', { available: false }),
    clip('tie', 36000, 39000, 'sentry'), clip('tie2', 36000, 38000, 'normal'),
    clip('unknown', 40000, null), clip('invalid', 41000, Infinity),
    clip('zero', 42000, 42000), clip('last', 55000, 60000, 'oemDashcam')
];
const walls = [-1, 0, 500, 1000, 2000, 3000, 6999, 7000, 7001, 28500, 30000,
    31000, 33500, 35000, 36000, 38000, 39000, 40000, 42000, 50000, 55000, 60000, 60001];
const blocked = new Set(['blocked|1', 'tie|1']);
check([], walls, blocked);
check(clips, walls, blocked);
blocked.add('long|1');
check(clips, walls, blocked);
blocked.clear();
check(clips, walls, blocked);

// Exercise the real player data-refresh path and both dashcam coverage lookups.
const p = Object.create(t.Player.prototype);
Object.assign(p, {
    blocked: new Map(), dvBad: new Set(), sidecars: new Map(), dvGeo: new Map(),
    dvAllowed: true, dvFailed: false, mode: null, _effectiveSpeed: () => 1,
    _emitSources() {}, _kick() {}, _updateState() {}, _loadSidecar: () => Promise.resolve()
});
globalThis.BYD.LensDewarp = {};
globalThis.BYD.DashcamView = {};
const grid = clip('grid', 10000, 20000, 'normal', { spanSrc: 'writer' });
const oem = clip('windshield', 8000, 10000, 'oemDashcam', { spanSrc: 'writer' });
const expired = clip('expired', 0, 1000, 'normal', { spanSrc: 'writer' });
p._setData({ segments: [grid, oem, expired] });
p.sidecars.set('grid|1', {});
const geo = { raw: false };
p.dvGeo.set('grid|1', geo);
assert.equal(p._dvOffer(10000).geo, geo, 'OEM seam should still offer the composite');
assert.equal(p._dvOffer(10999).geo, geo);
assert.equal(p._dvOffer(11000), null, 'OEM seam end is exclusive');
assert.equal(p._dvOemAt(9999), true);
assert.equal(p._dvOemAt(10000), false);
for (const w of [...walls, 9999, 10000, 10999, 11000, 19999, 20000]) {
    const ends = p.segEndMax;
    const offer = p._dvOffer(w), covered = p._dvOemAt(w);
    p.segEndMax = undefined;
    assert.deepEqual(p._dvOffer(w), offer);
    assert.equal(p._dvOemAt(w), covered);
    p.segEndMax = ends;
}
p.dvBad.add('windshield|1');
assert.equal(p._dvOffer(10000), null);
p.dvBad.clear();
p.blocked.set('windshield|1', true);
assert.equal(p._dvOffer(10000), null);
assert.equal(p._dvOemAt(9999), false);
p.blocked.clear();
p._setData({ segments: [clip('new', 100, 200)] });
assert.equal(p.segEndMax.length, 1);
assert.equal(p.segEndMax[0], 200);
p._setData({ segments: [] });
assert.equal(p.segEndMax.length, 0);

// Synthetic two-camera day: one-minute clips, queried in the final hour.
// Benchmark real source-availability + window-extension + scrub lookups.
const day = [];
for (let i = 0; i < 1440; i++) {
    day.push(clip(`m${i}`, i * 60000, (i + 1) * 60000));
    day.push(clip(`o${i}`, i * 60000, (i + 1) * 60000, 'oemDashcam'));
}
const queries = Array.from({ length: 2000 }, (_, i) => 23 * 3600000 + (i * 1777) % 3600000);
const buildStart = performance.now();
const ends = t.segmentEndMax(day);
const buildMs = performance.now() - buildStart;
function run(index) {
    let sum = 0;
    const start = performance.now();
    for (const w of queries) {
        sum += t.sourcesAt(day, w, blocked, index).length;
        sum += Number(t.hasFootage(day, w, w + 60000, blocked, index));
        sum += t.frameTarget(null, null, day, w, index).at;
    }
    return { ms: performance.now() - start, sum };
}
assert.equal(run(ends).sum, run().sum); // warm up both paths
const before = [], after = [];
for (let i = 0; i < 7; i++) {
    before.push(run().ms);
    after.push(run(ends).ms);
}
const median = a => a.sort((x, y) => x - y)[Math.floor(a.length / 2)];
console.log(`Timeline segment index: parity OK; ${day.length} clips, ${queries.length * 3} lookups per round`);
console.log(`Median linear ${median(before).toFixed(2)} ms, indexed ${median(after).toFixed(2)} ms; index build ${buildMs.toFixed(3)} ms, ${ends.byteLength} bytes`);
