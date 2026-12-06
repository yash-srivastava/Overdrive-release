'use strict';
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

// Minimal DOM model for the select/option/optgroup lifecycle used by the editor.
function element(tag) {
    const classes = new Set();
    const children = [];
    const listeners = {};
    const node = {
        tag, children, textContent: '', selected: false,
        classList: {
            add: (...names) => names.forEach(name => classes.add(name)),
            contains: name => classes.has(name),
            toggle: (name, on) => on ? classes.add(name) : classes.delete(name)
        },
        append(child) { children.push(child); },
        addEventListener(type, fn) { listeners[type] = fn; },
        change() { listeners.change(); }
    };
    if (tag === 'select') {
        Object.defineProperties(node, {
            options: { get: () => children.flatMap(c => c.tag === 'optgroup' ? c.children : [c]) },
            value: {
                get: () => (node.options.find(o => o.selected) || {}).value || '',
                set: v => {
                    const match = node.options.find(o => o.value === String(v));
                    node.options.forEach(o => { o.selected = o === match; });
                }
            }
        });
    }
    return node;
}

const BYD = { i18n: { t: key => key } };
const sandbox = { BYD, window: { BYD }, document: { createElement: element, addEventListener() {} } };
vm.runInNewContext(fs.readFileSync(path.resolve(__dirname, '../../main/assets/web/shared/automations.js'), 'utf8'), sandbox);
const page = BYD.automations;
const settle = () => new Promise(resolve => setImmediate(resolve));
let syncs = 0;
page._syncSaveDisabled = () => syncs++;

const cases = [
    ['app', 'loadAppList', 'app', [{ package: 'id', label: 'App' }, { package: 'other' }], ['App', 'other'], 'gone'],
    ['savedSeatPosition', 'loadPositionList', 'seat-position', [
        { id: 'id', name: 'Seat', source: 'user' }, { id: 'other', source: 'captured', profile: 'A' },
        { id: 'third', name: 'Slot', source: 'captured', profile: 'B' }
    ], ['Seat', 'other', 'Slot'], 'gone (automation.position_missing)'],
    ['audio', 'loadAudioList', 'audio', [{ name: 'id' }, { name: 'other' }], ['id', 'other'], 'gone automation.cond_signal_missing'],
    ['actionGroup', 'loadActionGroups', 'action-group', [{ id: 'id', name: 'Group' }, { id: 'other', name: 'Other' }], ['Group', 'Other'], 'gone automation.cond_signal_missing'],
    ['automationRef', 'loadAutomationRefs', 'automation-ref', [{ id: 'id', name: 'Rule' }, { id: 'other', name: 'Other' }], ['Rule', 'Other'], 'gone automation.cond_signal_missing']
];

(async () => {
    for (const [type, loader, css, items, labels, missing] of cases) {
        for (const initial of ['id', 'gone', '']) {
            let resolve;
            page[loader] = () => new Promise(r => { resolve = r; });
            const calls = [];
            const start = syncs;
            const picker = page.createInput({ type, label: 'Choose' }, initial, (el, value) => calls.push([el, value]));
            assert(picker.classList.contains(css));
            assert(picker.classList.contains('invalid'));
            assert.strictEqual(picker.options.length, 1);
            assert(picker.options[0].disabled && picker.options[0].hidden && picker.options[0].selected);
            assert.strictEqual(picker.options[0].textContent, 'Choose');
            assert.strictEqual(calls.length, 0);
            resolve(items);
            await settle();
            assert.strictEqual(syncs, start + 1);
            assert.strictEqual(picker.value, initial);
            assert.strictEqual(picker.classList.contains('invalid'), !initial);
            assert.deepStrictEqual(picker.options.slice(1).map(o => o.textContent), initial === 'gone' ? [...labels, missing] : labels);
            assert.strictEqual(calls.length, initial ? 1 : 0);
            if (initial) assert.deepStrictEqual(calls[0], [picker, initial]);
            if (type === 'savedSeatPosition') {
                assert.deepStrictEqual(picker.children.filter(c => c.tag === 'optgroup').map(c => c.label),
                    ['automation.positions_mine', 'automation.positions_from_car — A', 'automation.positions_from_car — B']);
            }
            picker.value = 'other';
            picker.change();
            assert.deepStrictEqual(calls[calls.length - 1], [picker, 'other']);
            assert(!picker.classList.contains('invalid'));
        }
        // The real loaders commonly recover a failed request as an empty list.
        page[loader] = () => Promise.resolve([]);
        const empty = page.createInput({ type, label: 'Choose' }, 'gone');
        await settle();
        assert.strictEqual(empty.value, 'gone');
        assert.strictEqual(empty.options[1].textContent, missing);
        assert(!empty.classList.contains('invalid'));

        page[loader] = () => Promise.reject(new Error('offline'));
        const start = syncs;
        const picker = page.createInput({ type, label: 'Choose' }, 'id', () => assert.fail('Unexpected value'));
        await settle();
        assert.strictEqual(syncs, start + 1);
        assert(picker.classList.contains('invalid'));
        assert.strictEqual(picker.options.length, 1);
    }
    console.log('Automation async picker regression: OK');
})().catch(err => { console.error(err); process.exitCode = 1; });
