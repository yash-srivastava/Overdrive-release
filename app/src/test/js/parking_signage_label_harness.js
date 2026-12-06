'use strict';

// Run with: node app/src/test/js/parking_signage_label_harness.js
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const src = fs.readFileSync(path.resolve(__dirname, '../../main/assets/web/shared/parking.js'), 'utf8');
const now = Date.UTC(2026, 2, 29, 12);
const FR = {
    'parking.signage_level': 'Niveau {n}', 'parking.signage_roof': 'Toit',
    'parking.signage_ground': 'Rez-de-chaussée', 'parking.signage_basement': 'Niveau -{n}',
    'parking.signage_zone': 'Zone {zone}', 'parking.signage_bay': 'Place {bay}', 'vehicle.day_compact': 'j'
};

function element() {
    return {
        style: {}, children: [], classList: { add() {}, remove() {} }, setAttribute() {}, getAttribute() {},
        appendChild(child) { this.children.push(child); }, set innerHTML(v) { this.html = v; this.children = []; }
    };
}

// Renders one list row for the session and returns its HTML.
async function row(catalog, signage, hours) {
    const nodes = {}, requests = [];
    class Clock extends Date { static now() { return now; } }
    const t = (key, vars) => {
        const s = catalog[key];
        return s == null ? key : s.replace(/\{(\w+)\}/g, (m, n) => (vars && vars[n] != null ? vars[n] : m));
    };
    const BYD = {
        i18n: { getLang: () => 'en', t }, clock: { time: () => '12:00' },
        units: { hourSuffix: () => 'h', minuteSuffix: () => 'm' }
    };
    const sandbox = {
        Date: Clock, BYD, window: { BYD }, Intl,
        document: { getElementById: id => nodes[id] || (nodes[id] = element()), querySelectorAll: () => [], createElement: element },
        fetch() { return new Promise(resolve => requests.push(resolve)); }
    };
    vm.runInNewContext(src, sandbox, { filename: 'parking.js' });
    sandbox.window.Parking.quickFilter(30);
    const session = { sessionId: 's1', startedMs: now - hours * 3600000, endedMs: now, safeZone: 'Home', signage };
    requests.shift()({ ok: true, json: () => Promise.resolve({ success: true, sessions: [session], total: 1 }) });
    await new Promise(resolve => setImmediate(resolve));
    return nodes.pkSessions.children.filter(el => el.className === 'park-card')[0].html;
}

(async function () {
    const read = { found: true, level: 'Level 2', zone: 'C', bay: '142', label: 'Level 2 · Zone C · Bay 142' };
    let html = await row(FR, read, 77);
    assert.ok(html.includes('Niveau 2 · Zone C · Place 142'), html);
    assert.ok(html.includes('>3 j 5h<'), html);
    html = await row({}, read, 77);
    assert.ok(html.includes('Level 2 · Zone C · Bay 142'), html);
    assert.ok(html.includes('>3d 5h<'), html);
    html = await row(FR, { found: true, level: 'Roof', label: 'Roof' }, 1);
    assert.ok(html.includes('<span>Toit</span>'), html);
    html = await row(FR, { found: true, level: 'B2', bay: '7', label: 'B2 · Bay 7' }, 1);
    assert.ok(html.includes('<span>Niveau -2 · Place 7</span>'), html);
    html = await row({}, { found: true, level: 'B2', bay: '7', label: 'B2 · Bay 7' }, 1);
    assert.ok(html.includes('<span>B2 · Bay 7</span>'), html);
    html = await row(FR, { found: true, level: 'G', label: 'G' }, 1);
    assert.ok(html.includes('<span>Rez-de-chaussée</span>'), html);
    html = await row({}, { found: true, level: 'G', label: 'G' }, 1);
    assert.ok(html.includes('<span>G</span>'), html);
    html = await row(FR, { found: true, level: 'LG', label: 'LG' }, 1);
    assert.ok(html.includes('<span>LG</span>'), html);
    console.log('parking_signage_label_harness: signage labels and day durations passed');
})().catch(err => { console.error(err); process.exitCode = 1; });
