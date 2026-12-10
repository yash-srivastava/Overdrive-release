'use strict';
// Simple mode hides Vehicle control's AC charge current section and Sound tab, so both report to the
// "Custom settings active" note (OverdriveAppShell.setCustomized), and Show opens the panel holding them.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const root = path.resolve(__dirname, '../../..');
let assertions = 0;
function check(actual, expected, message) {
  // JSON round trip: arrays built inside the vm sandbox belong to another realm.
  assert.deepEqual(JSON.parse(JSON.stringify(actual)), expected, message || 'unexpected value');
  assertions++;
}

let mode = 'simple';
const calls = [], listeners = {};
let tick = null;
const section = {id: 'acChargeCurrentSection', setAttribute() {}};
const soundTab = {id: 'soundTab'};
const context = {window: null, BYD: {}, VC_LITE: true, Promise, console: {log() {}, warn() {}, error() {}},
  localStorage: {getItem: () => null, setItem() {}}, navigator: {language: 'en'},
  setInterval: fn => { tick = fn; return 1; }, clearInterval() {},
  OverdriveAppShell: {uiMode: () => mode, setCustomized: (source, els) => calls.push([source, els.map(e => e.id)])},
  addEventListener: (type, fn) => { listeners['window:' + type] = fn; },
  document: {readyState: 'loading', documentElement: {setAttribute() {}, getAttribute() {}},
    addEventListener: (type, fn) => { listeners[type] = fn; },
    getElementById: id => (id === 'acChargeCurrentSection' ? section : null),
    querySelector: sel => (sel === '.vc-tab[data-panel="panelSound"]' ? soundTab : null),
    querySelectorAll: () => []}};
context.window = context;
const core = fs.readFileSync(path.join(root, 'app/src/main/assets/web/shared/core.js'), 'utf8');
const start = core.indexOf('BYD.i18n = (function () {');
const end = core.indexOf('\n})();', start) + '\n})();'.length;
assert.ok(start >= 0 && end > start);
vm.runInNewContext(core.slice(start, end), context, {filename: 'core-i18n.js', timeout: 1000});
vm.runInNewContext(fs.readFileSync(path.join(root, 'app/src/main/assets/web/shared/vehicle-control.js'), 'utf8'),
  context, {filename: 'vehicle-control.js', timeout: 1000});
const vc = context.VC;

// AC current: a limit below Max reports the section, Max or an unsupported car clears it, and an unread or
// failed read (a parked DiLink 5 answers null) makes no call, so the note neither flickers nor clears.
const ac = s => { vc.vehicleState.acChargeCurrentLimit = s; vc.updateAcChargeCurrentUI(); };
ac({supported: true, available: true, state: 3});
check(calls.pop(), ['acCurrent', ['acChargeCurrentSection']]);
ac({supported: true, available: true, state: 5});
check(calls.pop(), ['acCurrent', []]);
ac({supported: false, available: false, state: null});
check(calls.pop(), ['acCurrent', []]);
const quiet = calls.length;
ac({supported: true, available: true, state: null});
ac({supported: true, available: false, state: 2});
check(calls.length, quiet, 'an unread or failed AC read reports nothing');

// Engine sound: reported once known, the tab while it is on.
vc._engineSoundKnown = false;
vc.vehicleState.engineSoundOn = true;
vc.updateEngineSoundUI();
check(calls.length, quiet, 'an unknown engine sound reports nothing');
vc._engineSoundKnown = true;
vc.updateEngineSoundUI();
check(calls.pop(), ['engineSound', ['soundTab']]);
vc.vehicleState.engineSoundOn = false;
vc.updateEngineSoundUI();
check(calls.pop(), ['engineSound', []]);

// Cadence: Simple re-reads the engine sound with every AC current tick; classic and Advanced never do.
let acReads = 0, soundReads = 0;
vc.fetchAcChargeCurrentLimit = () => { acReads++; };
vc.fetchEngineSoundState = () => { soundReads++; };
for (const [m, sound] of [['simple', 1], ['advanced', 0], ['', 0]]) {
  mode = m; acReads = 0; soundReads = 0;
  vc.startAcChargeCurrentSync();
  tick();
  check([acReads, soundReads], [2, 2 * sound], 'cadence in mode "' + m + '"');
}

// Boot wiring in the new interface: a switch to Simple reads the engine sound now; Show (od:reveal) opens
// the closed panel that holds a revealed setting, never toggles an open one shut, and ignores tabs.
for (const name of ['refreshModelPickerNames', 'initLiteMode', 'bindControls', 'bindSafetyControls', 'bindStepUpControls',
  'bindRemoteKeyDiagControls', 'fetchSafetySettings', 'fetchRemoteKeyDiag', 'startStateSync', 'startAcChargeCurrentSync',
  'startCloudStatusSync', 'requestCloudLockRefresh', 'startCloudLockSync', 'initCloudModal', 'initVisibilitySync',
  'initViewModeToggle']) vc[name] = () => {};
vc.init();
mode = 'simple'; soundReads = 0;
listeners['window:od:ui-mode']();
check(soundReads, 1, 'a switch to Simple reads the engine sound');
mode = 'advanced';
listeners['window:od:ui-mode']();
check(soundReads, 1, 'a switch to Advanced does not');
let opened = null;
vc.togglePanel = id => { opened = id; };
const reveal = panel => listeners['od:reveal']({target: {closest: () => (panel ? {id: panel} : null)}});
vc._activePanel = 'panelClimate';
reveal('panelCharging');
check(opened, 'panelCharging');
opened = null;
vc._activePanel = 'panelCharging';
reveal('panelCharging');
check(opened, null, 'an open panel is not toggled shut');
reveal(null);
check(opened, null, 'a revealed tab opens no panel');
console.log(`PASS ${assertions} Vehicle control Simple-mode note assertions`);
