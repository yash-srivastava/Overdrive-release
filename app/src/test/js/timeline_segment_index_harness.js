// Run with Node.js; compare indexed playback lookups with their linear paths.
'use strict';
const assert = require('assert');
require('../../main/assets/web/shared/timeline-player.js');
const h = globalThis.BYD.tlplayer._internals;

function clip(id, start, end, extra = {}) {
    return Object.assign({ id, fp: 'fp', start, end, type: 'normal' }, extra);
}

function parity(segs, walls, blocked) {
    const ends = h.segmentEndIndex(segs);
    const player = Object.create(h.Player.prototype);
    globalThis.BYD.LensDewarp = {};
    globalThis.BYD.DashcamView = {};
    Object.assign(player, {
        segs, blocked, dvAllowed: true, dataReady: true, curItem: null,
        dvBad: new Set(), sidecars: new Map(), dvGeo: new Map(),
        _effectiveSpeed: () => 1
    });
    for (const s of segs) {
        player.sidecars.set(s.id + '|' + s.fp, {});
        player.dvGeo.set(s.id + '|' + s.fp, { raw: false });
    }
    for (const w of walls) {
        assert.deepStrictEqual(h.sourcesAt(segs, w, blocked, ends), h.sourcesAt(segs, w, blocked));
        assert.deepStrictEqual(h.landing(w, segs, blocked, ends), h.landing(w, segs, blocked));
        assert.strictEqual(h.nextPlayableStart(segs, w, blocked, ends), h.nextPlayableStart(segs, w, blocked));
        assert.strictEqual(h.hasFootage(segs, w, w + 3000, blocked, ends), h.hasFootage(segs, w, w + 3000, blocked));
        assert.deepStrictEqual(h.frameTarget(null, null, segs, w, ends), h.frameTarget(null, null, segs, w));
        player.segEnds = null;
        const offer = player._dvOffer(w), oem = player._dvOemAt(w);
        player.segEnds = ends;
        assert.deepStrictEqual(player._dvOffer(w), offer);
        assert.strictEqual(player._dvOemAt(w), oem);
    }
}

// A long clip must not be lost when a later clip ends first. Equal starts,
// exact end boundaries, unavailable/live rows, gaps, and OEM seams all matter.
const segs = [
    clip('long', 0, 12000, { spanSrc: 'writer' }),
    clip('short', 1000, 2000),
    clip('oem', 1000, 3000, { layout: 'single', spanSrc: 'writer' }),
    clip('unavailable', 2000, 999999, { available: false }),
    clip('live', 4000, null),
    clip('invalid', 4500, 4500),
    clip('event', 15000, 18000, { type: 'sentry', spanSrc: 'writer' }),
    clip('oem2', 18000, 21000, { type: 'oemDashcam', spanSrc: 'writer' })
];
const walls = [-1000, 0, 999, 1000, 1999, 2000, 2999, 3000, 3999, 4000,
    11999, 12000, 13500, 14000, 15000, 17000, 17999.5, 18000, 21000, 999999];
const blocked = new Set();
parity([], walls, blocked);
parity(segs, walls, blocked);
const ends = h.segmentEndIndex(segs);
assert.strictEqual(h.firstSegmentEndingAfter(ends, 3000), 0);
assert.strictEqual(h.firstSegmentEndingAfter(ends, 12000), 6);
assert.strictEqual(h.firstSegmentEndingAfter(ends, 21000), segs.length);
assert.deepStrictEqual(h.sourcesAt(segs, 2000, blocked, ends), ['mosaic', 'oem']);
assert.strictEqual(h.landing(12000, segs, blocked, ends).seg.id, 'event');
blocked.add('long|fp');
blocked.add('oem|fp');
assert.deepStrictEqual(h.sourcesAt(segs, 2000, blocked, ends), []);
assert.strictEqual(h.landing(2000, segs, blocked, ends).blockedSeg.id, 'long');
parity(segs, walls, blocked);
blocked.clear();
assert.deepStrictEqual(h.sourcesAt(segs, 2000, blocked, ends), ['mosaic', 'oem']);

// Deterministic overlapping and non-overlapping lists, with changing blocks.
let seed = 417;
function random(n) { seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0; return seed % n; }
for (let trial = 0; trial < 30; trial++) {
    const list = [], queries = [], fenced = new Set();
    let start = 0;
    for (let i = 0; i < 100; i++) {
        start += random(5000);
        const s = clip(String(i), start, start + random(15000), {
            type: ['normal', 'sentry', 'oemDashcam'][random(3)],
            available: random(7) !== 0, spanSrc: 'writer'
        });
        if (random(13) === 0) s.end = null;
        if (random(5) === 0) fenced.add(s.id + '|fp');
        list.push(s);
        queries.push(start, start - 1000);
        if (s.end !== null) queries.push(s.end, s.end + 1000);
    }
    parity(list, queries, fenced);
}

// _setData owns index lifetime, including a replacement with no clips.
const p = Object.create(h.Player.prototype);
Object.assign(p, { _emitSources() {}, _kick() {}, _updateState() {} });
p._setData({ segments: [segs[6], segs[0]] });
assert.deepStrictEqual(p.segs.map(s => s.id), ['long', 'event']);
assert.deepStrictEqual(Array.from(p.segEnds), [12000, 18000]);
p._setData({ segments: [segs[1]] });
assert.deepStrictEqual(Array.from(p.segEnds), [2000]);
p._setData({ segments: [] });
assert.strictEqual(p.segEnds.length, 0);
console.log('timeline segment index: OK');

// Optional timing probe; never impose timing assertions on CI.
if (process.argv.includes('--benchmark')) {
    const { performance } = require('perf_hooks');
    const base = 1760000000000;
    for (const n of [1000, 5000, 20000]) {
        const list = Array.from({ length: n }, (_, i) => {
            const start = base + Math.floor(i / 2) * 30000;
            return clip(String(i), start, start + 30000, { type: i % 2 ? 'oemDashcam' : 'normal' });
        });
        const fenced = new Map();
        for (let i = 0; i < n; i += 29) fenced.set(i + '|fp', true);
        const index = h.segmentEndIndex(list);
        const queries = Array.from({ length: 2000 }, (_, i) =>
            base + Math.floor(n / 2 * 0.75 + i * 17 % Math.floor(n / 2 * 0.24)) * 30000 + 1234);
        function run(ends) {
            let digest = 0;
            const t = performance.now();
            for (const w of queries) {
                const s = h.sourcesAt(list, w, fenced, ends);
                const l = h.landing(w, list, fenced, ends);
                digest += s.length + (l.seg ? Number(l.seg.id) : 0)
                    + Number(h.hasFootage(list, w, w + 1000, fenced, ends))
                    + Number(h.nextPlayableStart(list, w, fenced, ends) === w);
            }
            return { us: (performance.now() - t) * 1000 / queries.length, digest };
        }
        for (let i = 0; i < 2; i++) { run(null); run(index); }
        const old = [], fast = [], build = [];
        for (let i = 0; i < 7; i++) {
            const t = performance.now();
            for (let j = 0; j < 100; j++) h.segmentEndIndex(list);
            build.push((performance.now() - t) / 100);
            const a = i % 2 ? run(index) : run(null);
            const b = i % 2 ? run(null) : run(index);
            assert.strictEqual(a.digest, b.digest);
            old.push((i % 2 ? b : a).us);
            fast.push((i % 2 ? a : b).us);
        }
        const median = a => a.sort((x, y) => x - y)[3];
        console.log(`${n} clips: ${median(old).toFixed(2)} -> ${median(fast).toFixed(2)} us/query; index build ${median(build).toFixed(3)} ms`);
    }
}
