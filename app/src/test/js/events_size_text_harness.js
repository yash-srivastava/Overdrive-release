'use strict';

// Run with: node app/src/test/js/events_size_text_harness.js
// Recording sizes on the Events page come from the raw bytes, with the daemon's
// decimal steps and the catalog units; the daemon's text is only the fallback.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const src = fs.readFileSync(path.resolve(__dirname, '../../main/assets/web/shared/events.js'), 'utf8');

function load(lang, catalog) {
    const t = (key, vars) => {
        const s = catalog[key];
        return s == null ? key : s.replace(/\{(\w+)\}/g, (m, n) => (vars && vars[n] != null ? vars[n] : m));
    };
    const sandbox = { window: {}, document: {}, console };
    sandbox.window.BYD = { i18n: { getLang: () => lang, t } };
    sandbox.BYD = sandbox.window.BYD;
    vm.createContext(sandbox);
    vm.runInContext(src, sandbox, { filename: 'events.js' });
    return sandbox.window.BYD.events;
}

const FR = { 'storage.unit_b': '{n} o', 'storage.unit_kb': '{n} Ko', 'storage.unit_mb': '{n} Mo', 'storage.unit_gb': '{n} Go' };
const fr = load('fr', FR);
assert.strictEqual(fr._sizeText(12345678, '12.3 MB'), '12,3 Mo');
assert.strictEqual(fr._sizeText(2500000000, '2.5 GB'), '2,5 Go');
assert.strictEqual(fr._sizeText(1500, '1.5 KB'), '1,5 Ko');
assert.strictEqual(fr._sizeText(999, '999 B'), '999 o');
assert.strictEqual(fr._sizeText(undefined, '12.3 MB'), '12.3 MB', 'no bytes: daemon text');
assert.strictEqual(fr._sizeText(undefined, ''), '');

const en = load('en', {});
assert.strictEqual(en._sizeText(12345678, ''), '12.3 MB', 'missing keys: English units');
assert.strictEqual(en._sizeText(0, '0 B'), '0 B');

console.log('events_size_text_harness: sizes, units and fallbacks passed');
