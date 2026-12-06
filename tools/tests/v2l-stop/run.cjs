'use strict';
// V2L row on Vehicle Controls: hidden on a car that never showed V2L, and once shown, Stop stays
// usable (and is what the switch sends) when a later state read fails.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const root = path.resolve(__dirname, '../../..');
let assertions = 0;
function check(actual, expected, message) { assert.equal(actual, expected, message); assertions++; }
function element(id) {
  const classes = new Set();
  return {id, style: {}, textContent: '', disabled: false,
    classList: {add: name => classes.add(name), remove: name => classes.delete(name),
      contains: name => classes.has(name)}};
}
const nodes = Object.fromEntries(['v2lSection', 'btnV2lToggle', 'v2lReadout'].map(id => [id, element(id)]));
const posts = [];
const context = {window: null, document: {readyState: 'loading', addEventListener() {},
  getElementById: id => nodes[id] || null, querySelectorAll: () => []},
  BYD: {i18n: {t: key => key}}, VC_LITE: true, Promise, setTimeout() {}, setInterval() {},
  fetch: () => new Promise(() => {}),
  localStorage: {getItem: () => null, setItem() {}}, console: {log() {}, debug() {}, error() {}}};
context.window = context;
const script = fs.readFileSync(path.join(root, 'app/src/main/assets/web/shared/vehicle-control.js'), 'utf8');
vm.runInNewContext(script, context, {filename: 'vehicle-control.js', timeout: 1000});
const vc = context.VC;
const handlers = {};
vc.bindBtn = (id, handler) => { handlers[id] = handler; };
vc.apiPost = (url, body) => { posts.push(body.action); return {then() {}}; };
vc.bindControls();
assert.ok(handlers.btnV2lToggle, 'the V2L switch is bound');

function show(v2l) {
  vc.vehicleState.v2l = v2l;
  vc._v2lPending = false;
  vc.updateV2lUI();
  return {shown: nodes.v2lSection.style.display !== 'none', enabled: !nodes.btnV2lToggle.disabled,
    on: nodes.btnV2lToggle.classList.contains('on')};
}

// A car without V2L (or one that never read) keeps the row hidden.
let row = show({success: true, supported: false, state: 'unknown'});
check(row.shown, false, 'no V2L: hidden');
handlers.btnV2lToggle();
check(posts.length, 0, 'no V2L: nothing sent');

// Off without the adapter: shown, but no start.
row = show({success: true, supported: true, state: 'off', adapterConnected: false});
check(row.shown, true); check(row.enabled, false); check(row.on, false);

// Off with the adapter: a press starts.
row = show({success: true, supported: true, state: 'off', adapterConnected: true});
check(row.enabled, true);
handlers.btnV2lToggle();
check(posts.pop(), 'start');

// Running: a press stops.
row = show({success: true, supported: true, state: 'running', adapterConnected: true});
check(row.on, true); check(row.enabled, true);
handlers.btnV2lToggle();
check(posts.pop(), 'stop');

// The state read fails while V2L is on: the row stays, still lit, and a press still stops.
for (const failed of [{success: true, supported: false, state: 'unknown'},
  {success: true, supported: true, state: 'unknown', adapterConnected: null}]) {
  row = show(failed);
  check(row.shown, true, 'failed read: row stays');
  check(row.enabled, true, 'failed read: Stop stays usable');
  check(row.on, true, 'failed read: last known on');
  handlers.btnV2lToggle();
  check(posts.pop(), 'stop', 'failed read: sends stop, never start');
}

// A failed read after an off reading still offers Stop, the safe direction.
show({success: true, supported: true, state: 'off', adapterConnected: true});
row = show({success: true, supported: false, state: 'unknown'});
check(row.enabled, true); check(row.on, false);
handlers.btnV2lToggle();
check(posts.pop(), 'stop');

console.log(`v2l stop: ${assertions} assertions passed`);
