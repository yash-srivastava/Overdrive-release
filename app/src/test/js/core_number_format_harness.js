'use strict';

// Run with: node app/src/test/js/core_number_format_harness.js
// BYD.units.num / size / money / dist / speed / pressure write numbers in the app
// language and place the currency symbol from the catalog; English stays as before.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const web = path.resolve(__dirname, '../../main/assets/web');
const source = fs.readFileSync(path.join(web, 'shared/core.js'), 'utf8');
const start = source.indexOf('BYD.units = {');
const end = source.indexOf('\n};', start);
assert(start >= 0 && end > start);
const unitsSource = source.slice(start, end + 3);

function load(lang, catalog) {
    const lookup = key => key.split('.').reduce((cur, part) => (cur == null ? null : cur[part]), catalog);
    const t = (key, vars) => {
        const s = lookup(key);
        return s == null ? key : s.replace(/\{(\w+)\}/g, (m, n) => (vars && vars[n] != null ? vars[n] : m));
    };
    const sandbox = { BYD: { i18n: { getLang: () => lang, t } } };
    vm.runInNewContext(unitsSource, sandbox);
    return sandbox.BYD.units;
}

const catalog = lang => JSON.parse(fs.readFileSync(path.join(web, 'i18n', lang + '.json'), 'utf8'));

const fr = load('fr', catalog('fr'));
assert.strictEqual(fr.num(12.34, 1), '12,3');
assert.strictEqual(fr.num(12345.6, 1), '12345,6', 'no grouping');
assert.strictEqual(fr.num(7, 2), '7,00');
assert.strictEqual(fr.size(12.34, 'MB', 1), '12,3 Mo');
assert.strictEqual(fr.size(512, 'B', 0), '512 o');
assert.strictEqual(fr.money(3.456, '€'), '3,46 €');
assert.strictEqual(fr.money(23.4, '€', 1), '23,4 €');
assert.strictEqual(fr.money(3.4, 'CHF '), '3,40 CHF', 'trailing space of the symbol trimmed');
assert.strictEqual(fr.dist(12345.64, 1), '12345,6 km');
assert.strictEqual(fr.dist(12345.6), '12346 km', 'whole distances unchanged');
assert.strictEqual(fr.speed(45.34), '45,3 km/h');
fr.pressureMode = 'bar';
assert.strictEqual(fr.pressure(245), '2,45 bar');
fr.pressureMode = 'psi';
assert.strictEqual(fr.pressureVal(250), '36,3');
fr.pressureMode = 'kpa';
assert.strictEqual(fr.pressureVal(250.4), '250', 'kPa stays whole');
fr.mode = 'mi';
assert.strictEqual(fr.dist(10, 1), '6,2 mi');
assert.strictEqual(fr.speed(100), '62,1 mph');

const en = load('en', catalog('en'));
assert.strictEqual(en.num(12.34, 1), '12.3');
assert.strictEqual(en.size(1.25, 'GB', 2), '1.25 GB');
assert.strictEqual(en.money(3.456, '€'), '€3.46');
assert.strictEqual(en.money(3.4, 'CHF '), 'CHF 3.40');
assert.strictEqual(en.dist(12345.64, 1), '12345.6 km');
assert.strictEqual(en.speed(45.34), '45.3 km/h');
assert.strictEqual(en.pressure(250), '36.3 PSI');

const bare = load('en', {});
assert.strictEqual(bare.size(12.34, 'MB', 1), '12.3 MB', 'missing key: English unit');
assert.strictEqual(bare.money(3.4, '$'), '$3.40', 'missing key: symbol first');

console.log('core_number_format_harness: numbers, sizes, money, distances, speeds and pressures passed');
