/* Run with node app/src/test/js/timeline_active_moment_harness.js. */
'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { performance } = require('node:perf_hooks');
const context = {};
vm.runInNewContext(fs.readFileSync(path.join(__dirname,
    '../../main/assets/web/shared/timeline-view.js'), 'utf8'), context);
const { ActiveMomentIndex, buildMoments } = context.BYD.tlview._internals;
const index = new ActiveMomentIndex();
const base = 1760000000000;

// Previous linear lookup, including player preference, padding and tie order.
function original(list, t, itemId) {
    let best = null;
    for (const m of list) {
        const end = m.end != null ? m.end : m.start + 1000;
        if (t < m.start - 250 || t >= end + 250) continue;
        if (m.id === itemId) return m.id;
        if (!best || m.start > best.start) best = m;
    }
    return best ? best.id : null;
}
let comparisons = 0;
function compare(list, times) {
    const byId = new Map(list.map(m => [m.id, m]));
    for (const t of times) {
        for (const itemId of [null, 'missing', ...byId.keys()]) {
            assert.equal(index.find(list, t, byId.get(itemId)), original(list, t, itemId));
            comparisons++;
        }
    }
}
const fixture = Object.freeze([
    { id: 'later-display', start: base + 1000, end: base + 2000 },
    { id: 'long', start: base, end: base + 9000 },
    { id: 'same-start', start: base + 1000, end: base + 3000 },
    { id: 'unknown', start: base + 5000, end: null },
    { id: 'short', start: base + 6000, end: base + 5900 }
]);
const times = [-251, -250, 749, 750, 2249, 2250, 3249, 3250, 4749, 4750,
    5749, 5750, 6149, 6150, 6249, 6250, 9249, 9250].map(t => base + t);
compare(fixture, times);
compare(fixture.slice().reverse(), times); // tie order changes on replacement
compare([], times);
compare([{ id: 'long', start: base, end: base + 1 }], times); // same ID, new bounds

let seed = 0x7b34d12;
function rand(n) {
    seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
    return (seed >>> 8) % n;
}
for (let run = 0; run < 80; run++) {
    const segments = Array.from({ length: rand(60) }, (_, i) => {
        const start = base + rand(50) * 1000;
        return { id: String(i), start, end: rand(5) ? start + rand(30) * 1000 : null,
            type: ['sentry', 'proximity', 'replay'][rand(3)] };
    });
    const list = buildMoments(segments, segments.map(s => ({ rec: s.id, kind: 'motion', t0: s.start + 1000 })));
    Object.freeze(list);
    compare(list, Array.from({ length: 25 }, () => base + rand(80000)));
}

// Count reads on a warm lookup with many expired clips hiding an older long clip.
// A backward linear scan would still traverse half the history in this case.
let reads = 0;
const large = Array.from({ length: 10000 }, (_, i) => ({ id: String(i),
    get start() { reads++; return base + i * 1000; },
    get end() { reads++; return base + (i === 0 ? 20000000 : i * 1000 + 100); }
})).reverse();
const t = base + 5000600;
index.find(large, t, null); // build once per data revision
reads = 0;
const expected = original(large, t, null), oldReads = reads;
reads = 0;
assert.equal(index.find(large, t, null), expected);
const newReads = reads;
assert.equal(expected, '0');
assert.equal(oldReads, 30000);
assert(newReads < 30, 'warm lookup must not scan expired intervals');

// Synthetic timings use ordinary properties, not the instrumented getters.
const data = large.map(m => ({ id: m.id, start: m.start, end: m.end }));
const queries = Array.from({ length: 10000 }, (_, i) => base + (i * 7919 % 10000000));
const buildAt = performance.now();
index.rebuild(data);
const buildMs = performance.now() - buildAt;
function measure(fn) {
    let checksum = 0;
    const start = performance.now();
    for (const q of queries) checksum += Number(fn(q));
    return { ms: performance.now() - start, checksum };
}
const scan = q => original(data, q, null);
const indexed = q => index.find(data, q, null);
measure(scan); measure(indexed); // warm up
const before = measure(scan), after = measure(indexed);
assert.equal(after.checksum, before.checksum);
console.log(`${comparisons} reference comparisons passed; warm lookup: ${oldReads} -> ${newReads} bound reads`);
console.log(`10,000 synthetic lookups: ${before.ms.toFixed(2)} -> ${after.ms.toFixed(2)} ms; index build ${buildMs.toFixed(2)} ms`);
