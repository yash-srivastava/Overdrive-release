// Run with Node.js from any directory. Drives the real BYD.surveillance.applyAssistOffUI with a
// minimal DOM: D50F shows only the DMS + SLW rows; the Sealion 7 profile shows all five rows plus
// the while-driving opt-in.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const source = fs.readFileSync(path.join(__dirname,
    '../../main/assets/web/shared/surveillance.js'), 'utf8');

function mount(config) {
    const els = new Map();
    function el(id) {
        const attrs = {};
        const row = { style: {} };
        return {
            id, checked: false, disabled: true, style: {}, textContent: '',
            row,
            closest() { return row; },
            querySelector() { return null; },
            setAttribute(k, v) { attrs[k] = String(v); },
            getAttribute(k) { return attrs[k] === undefined ? null : attrs[k]; }
        };
    }
    const document = {
        getElementById(id) { if (!els.has(id)) els.set(id, el(id)); return els.get(id); },
        querySelector() { return null; }, querySelectorAll() { return []; },
        addEventListener() {}, readyState: 'loading', body: {}
    };
    const window = { document, addEventListener() {}, location: { search: '' } };
    const ctx = { window, document, console, setTimeout() {}, clearTimeout() {},
        BYD: { i18n: { t: (k) => k } }, localStorage: { getItem() { return null; }, setItem() {} } };
    ctx.globalThis = ctx;
    vm.createContext(ctx);
    vm.runInContext(source, ctx);
    const s = ctx.BYD.surveillance;
    Object.assign(s.config, config);
    s.applyAssistOffUI();
    const state = {};
    for (const c of ['cpd', 'lda', 'elka', 'dms', 'slw', 'whileDriving']) {
        const t = document.getElementById(s._assistOffInputId(c));
        state[c] = { enabled: !t.disabled, hidden: t.row.style.display === 'none', checked: t.checked };
    }
    state.section = document.getElementById('survAssistOffSection').getAttribute('data-i18n');
    return state;
}

let passed = 0;
function test(name, fn) { fn(); passed++; console.log('PASS ' + name); }

test('D50F shows DMS and SLW only, enabled, with the D50F heading', () => {
    const st = mount({ assistOffAvailable: false, assistOffDmsAvailable: true,
        assistOff: { cpd: false, lda: false, elka: false, dms: true, slw: true } });
    for (const c of ['dms', 'slw']) {
        assert.deepStrictEqual([st[c].enabled, st[c].hidden, st[c].checked], [true, false, true], c);
    }
    for (const c of ['cpd', 'lda', 'elka', 'whileDriving']) assert.strictEqual(st[c].hidden, true, c);
    assert.strictEqual(st.section, 'surveillance.assist_off_section_d50f');
});

test('Sealion 7 profile shows and enables all five rows including SLW', () => {
    const st = mount({ assistOffAvailable: true, assistOffDmsAvailable: false,
        assistOff: { cpd: true, lda: false, elka: false, dms: false, slw: true } });
    for (const c of ['cpd', 'lda', 'elka', 'dms', 'slw']) {
        assert.deepStrictEqual([st[c].enabled, st[c].hidden], [true, false], c);
    }
    assert.strictEqual(st.slw.checked, true);
    assert.strictEqual(st.section, 'surveillance.assist_off_section');
});

test('Sealion 7 profile offers the while-driving opt-in, default off', () => {
    const off = mount({ assistOffAvailable: true, assistOffDmsAvailable: false,
        assistOff: { cpd: true, lda: false, elka: false, dms: false, slw: false } });
    assert.deepStrictEqual([off.whileDriving.enabled, off.whileDriving.hidden,
        off.whileDriving.checked], [true, false, false]);
    const on = mount({ assistOffAvailable: true, assistOffDmsAvailable: false,
        assistOff: { cpd: true, lda: false, elka: false, dms: false, slw: false, whileDriving: true } });
    assert.strictEqual(on.whileDriving.checked, true);
    const other = mount({ assistOffAvailable: false, assistOffDmsAvailable: false,
        assistOff: { whileDriving: true } });
    assert.deepStrictEqual([other.whileDriving.enabled, other.whileDriving.hidden], [false, false]);
});

test('Other cars: all five rows visible but disabled', () => {
    const st = mount({ assistOffAvailable: false, assistOffDmsAvailable: false,
        assistOff: { cpd: false, lda: false, elka: false, dms: false, slw: false } });
    for (const c of ['cpd', 'lda', 'elka', 'dms', 'slw']) {
        assert.deepStrictEqual([st[c].enabled, st[c].hidden], [false, false], c);
    }
});

console.log(passed + '/4 assist-off D50F row tests passed');
