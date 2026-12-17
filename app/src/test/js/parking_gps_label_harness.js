'use strict';

// Run with: node app/src/test/js/parking_gps_label_harness.js
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const src = fs.readFileSync(path.resolve(__dirname, '../../main/assets/web/shared/parking.js'), 'utf8');
const now = Date.UTC(2026, 2, 29, 12);
const FR = { 'parking.gps_fresh': 'GPS récent', 'parking.gps_stale': 'GPS ancien · parking ?' };

function element() {
    return {
        style: {}, children: [], classList: { add() {}, remove() {} }, setAttribute() {}, getAttribute() {},
        appendChild(child) { this.children.push(child); }, set innerHTML(v) { this.html = v; this.children = []; }
    };
}

// Renders one list row for a session with the given GPS fix and returns its HTML.
async function row(catalog, lang, gps) {
    const nodes = {}, requests = [];
    class Clock extends Date { static now() { return now; } }
    const t = (key, vars) => {
        const s = catalog[key];
        return s == null ? key : s.replace(/\{(\w+)\}/g, (m, n) => (vars && vars[n] != null ? vars[n] : m));
    };
    const BYD = {
        i18n: { getLang: () => lang, t }, clock: { time: () => '12:00' },
        units: { hourSuffix: () => 'h', minuteSuffix: () => 'm' }
    };
    const sandbox = {
        Date: Clock, BYD, window: { BYD }, Intl,
        document: { getElementById: id => nodes[id] || (nodes[id] = element()), querySelectorAll: () => [], createElement: element },
        fetch() { return new Promise(resolve => requests.push(resolve)); }
    };
    vm.runInNewContext(src, sandbox, { filename: 'parking.js' });
    sandbox.window.Parking.quickFilter(30);
    const session = { sessionId: 's1', startedMs: now - 3600000, endedMs: now, gps };
    requests.shift()({ ok: true, json: () => Promise.resolve({ success: true, sessions: [session], total: 1 }) });
    await new Promise(resolve => setImmediate(resolve));
    return nodes.pkSessions.children.filter(el => el.className === 'park-card')[0].html;
}

(async function () {
    // English: short values under the card's "GPS" label, radius kept for a coarse fix.
    let html = await row({}, 'en', { quality: 'FRESH' });
    assert.ok(html.includes('Current when parked'), html);
    html = await row({}, 'en', { quality: 'RECENT', accuracy: 150 });
    assert.ok(html.includes('A few minutes old (±150 m)'), html);
    html = await row({}, 'en', { quality: 'STALE' });
    assert.ok(html.includes('May be old — garage?'), html);
    html = await row({}, 'en', null);
    assert.ok(html.includes('No signal'), html);
    // Other languages keep their full, already translated label until the short keys are translated.
    html = await row(FR, 'fr', { quality: 'FRESH' });
    assert.ok(html.includes('GPS récent') && !html.includes('gps_short'), html);
    html = await row(FR, 'fr', { quality: 'STALE' });
    assert.ok(html.includes('GPS ancien · parking ?'), html);
    console.log('parking_gps_label_harness: short GPS card values passed');
})().catch(err => { console.error(err); process.exitCode = 1; });
