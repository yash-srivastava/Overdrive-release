// Run with node tools/test-parked-slw.js. No network or vehicle access.
'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const asset = name => fs.readFileSync(path.join(__dirname, '../app/src/main/assets/web', name), 'utf8');
const english = JSON.parse(asset('i18n/en.json')).surveillance;
const elements = {};
for (const [, id] of asset('local/surveillance.html').matchAll(/id="(survAssistOff\w+)"/g)) {
    const desc = { getAttribute() {}, setAttribute() {} };
    elements[id] = {
        style: {}, getAttribute() {}, setAttribute() {},
        querySelector: () => desc, closest: () => elements[id + 'Row']
    };
}
const window = {
    BYD: { i18n: { t: key => english[key.split('.')[1]] }, utils: {} },
    document: { getElementById: id => elements[id] }
};
window.window = window;
vm.runInNewContext(asset('shared/surveillance.js'), window);
const ui = window.SurvSettings;
const input = elements.survAssistOffSlw;

function profile(flags, controls) {
    Object.assign(ui.config, {
        assistOffAvailable: false, assistOffDmsAvailable: false, assistOffSlwOnly: false, assistOffConfirmModel: false, assistOffParked: {}
    }, flags);
    ui.applyAssistOffUI();
    for (const control of ui._assistOffControls) {
        const id = ui._assistOffInputId(control);
        assert.equal(elements[id].disabled, !controls.includes(control), control);
        if (controls.length) assert.equal(elements[id + 'Row'].style.display === 'none',
            !controls.includes(control), id);
    }
}

async function test() {
    ui.config.assistOff.slw = true;
    profile({}, []);
    assert.equal(input.checked, true);
    assert.match(elements.survAssistOffUnavailableHint.textContent, /No compatible/);
    ui.config.assistOff.slw = false;
    profile({ assistOffSlwOnly: true, assistOffConfirmModel: true }, ['slw']);
    assert.equal(elements.survAssistOffUnavailableHint.style.display, 'block');
    assert.match(elements.survAssistOffUnavailableHint.textContent, /confirm.*Settings/);
    profile({ assistOffAvailable: true }, ['cpd', 'lda', 'elka', 'dms', 'slw', 'whileDriving']);
    profile({ assistOffDmsAvailable: true }, ['dms', 'slw']);
    profile({ assistOffParked: { cpd: true } }, ['cpd']);
    profile({ assistOffParked: { lda: true, slw: true } }, ['slw', 'lda']);
    profile({ assistOffSlwOnly: true }, ['slw']);
    assert.equal(elements.survAssistOffSection.style.display, 'none');
    assert.equal(elements.survAssistOffUnavailableHint.style.display, 'none');
    assert.match(elements.survAssistOffSlwRow.querySelector().textContent, /0 km\/h/);
    const writes = [];
    ui.savedConfig = {};
    ui._writeJson = async (url, body) => writes.push([url, JSON.parse(JSON.stringify(body))]);
    async function toggle(on) {
        input.checked = on;
        ui.toggleAssistOff('slw');
        await new Promise(resolve => setImmediate(resolve));
    }
    await toggle(true);
    assert.equal(input.checked, false);
    window.BYD.utils.confirmDialog = () => false;
    await toggle(true);
    assert.equal(input.checked, false);
    assert.deepEqual(writes, []);
    window.BYD.utils.confirmDialog = () => true;
    await toggle(true);
    assert.equal(ui.savedConfig.assistOff.slw, true);
    await toggle(false);
    assert.deepEqual(writes, [true, false].map(slw => ['/api/surveillance/config', { assistOffScope: 'parked', assistOff: { slw } }]));
    const parked = { slw: true, lda: true, cpd: true };
    profile({ assistOffParked: parked }, Object.keys(parked));
    assert.equal(elements.survAssistOffSection.style.display, '');
    for (const control of ['lda', 'cpd']) {
        const el = elements[ui._assistOffInputId(control)];
        let consent;
        window.BYD.utils.confirmDialog = opts => { consent = opts; return false; };
        el.checked = true;
        ui.toggleAssistOff(control);
        await new Promise(resolve => setImmediate(resolve));
        assert.ok(consent.danger);
        assert.match(consent.body, /P at 0 km\/h/);
        assert.doesNotMatch(consent.body, /Sealion|while driving/);
        if (control === 'cpd') assert.match(consent.body, /child left in the car/);
        assert.equal(el.checked, false);
        const count = writes.length;
        window.BYD.utils.confirmDialog = () => true;
        el.checked = true;
        ui.toggleAssistOff(control);
        await new Promise(resolve => setImmediate(resolve));
        assert.deepEqual(writes.slice(count), [['/api/surveillance/config', { assistOffScope: 'parked', assistOff: { [control]: true } }]]);
    }
    profile({ assistOffAvailable: true }, [...Object.keys(parked), 'elka', 'dms', 'whileDriving']);
    assert.match(elements.survAssistOffCpdRow.querySelector().textContent, /Sealion/);
    profile({ assistOffParked: parked }, Object.keys(parked));
    const countBefore = writes.length;
    window.BYD.utils.confirmDialog = () => {
        ui.config.assistOffAvailable = true;
        return true;
    };
    await toggle(true);
    assert.equal(writes.length, countBefore);
    window.BYD.utils.confirmDialog = () => true;
    profile({ assistOffDmsAvailable: true }, ['dms', 'slw']);
    await toggle(true);
    assert.equal(writes.at(-1)[1].assistOffScope, 'd50f');
    await toggle(false);
    profile({ assistOffSlwOnly: true }, ['slw']);
    ui._writeJson = async () => { throw new Error('Save failed'); };
    await toggle(true);
    assert.equal(input.checked, false);
    assert.equal(ui.savedConfig.assistOff.slw, false);
}

test().catch(error => { console.error(error); process.exitCode = 1; });
