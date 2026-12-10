/* Run with node app/src/test/js/widget_engine_decimal_mark_harness.js. */
'use strict';
// The builder preview writes decimals and the motor's "rpm" as the car does (GlassShownNumbersTest, GlassCustomView):
// only shown text changes; evaluation, comparisons and the stored document keep '.' and "rpm".
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const source = fs.readFileSync(path.join(__dirname,
    '../../main/assets/web/shared/widget-builder/engine.js'), 'utf8');

const window = {};
vm.runInNewContext(source, { window, performance: { now: () => 0 } });
const ODW = window.ODW;
const car = { charge_power: 7.4, tyre_fl: 2.46, trip_km: 12.5, tyre_unit: 'bar' };
const lookup = id => (id in car ? car[id] : null);
const shown = (src, mark) => ODW.evaluate(ODW.parse(src), lookup, mark);
const plain = src => ODW.evaluate(ODW.parse(src), lookup);

// English shows exactly what the expression evaluates
for (const src of ["fmt(charge_power, 1)", "fmt(charge_power, 1) + ' kW'", 'tyre(tyre_fl)', 'charge_power * 2', "fmt(charge_power, 1) == '7.4'"]) {
    assert.deepStrictEqual(shown(src, '.'), plain(src), src);
}
assert.strictEqual(plain('fmt(charge_power, 1)'), '7.4');

// French shows a comma only in the text
assert.strictEqual(shown("fmt(charge_power, 1) + ' kW'", ','), '7,4 kW');
assert.strictEqual(shown("'lowest ' + tyre(tyre_fl) + ' bar'", ','), 'lowest 2,5 bar');
assert.strictEqual(shown('fmt(-0.5, 2)', ','), '-0,50');
assert.ok(Math.abs(shown('charge_power * 2', ',') - 14.8) < 1e-9);
assert.strictEqual(ODW.tyreText(2.46, 'psi', ','), '35,7');
assert.strictEqual(ODW.tyreText(2.46, 'kPa', ','), '246');
assert.strictEqual(ODW.tyreText(2.46, 'bar'), '2.5');

// comparisons and conditions still read the point
assert.strictEqual(shown("fmt(charge_power, 1) == '7.4'", ','), true);
assert.strictEqual(shown("fmt(charge_power, 1) != '7.4'", ','), false);
assert.strictEqual(shown("fmt(charge_power, 1) == '7.4' ? fmt(trip_km, 1) + ' km' : 'other'", ','), '12,5 km');

// a widget: text holes and units show the page's way, other layers and the document keep '.' and "rpm"
const doc = { size: 'small', layers: [
    { type: 'text', text: '{trip_km:1}', unit: 'rpm' },
    { type: 'text', text: "=fmt(charge_power, 1)", unit: "='rpm'" },
    { type: 'car', phase: '=fmt(charge_power, 1)' },
] };
const stored = JSON.stringify(doc);
const w = new ODW.Widget(doc);
w.env.mark = ',';
w.env.unitLabel = u => (u === 'rpm' ? 'tr/min' : u);
w.bind(car, false);
assert.strictEqual(w.str(w.layers[0], 'text'), '12,5');
assert.strictEqual(w.str(w.layers[0], 'unit'), 'tr/min');
assert.strictEqual(w.str(w.layers[1], 'text'), '7,4');
assert.strictEqual(w.str(w.layers[1], 'unit'), 'rpm', 'a computed unit shows as it evaluates, as on the car');
assert.strictEqual(w.layers[2].vals.phase, '7.4');
assert.strictEqual(JSON.stringify(doc), stored);

const en = new ODW.Widget(doc);
en.bind(car, false);
assert.strictEqual(en.str(en.layers[0], 'text'), '12.5');
assert.strictEqual(en.str(en.layers[0], 'unit'), 'rpm');

console.log('widget_engine_decimal_mark_harness: ok');
