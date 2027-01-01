'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const root = path.resolve(__dirname, '../../..');
const source = fs.readFileSync(path.join(root, 'app/src/main/assets/web/shared/key-mapping.js'), 'utf8');
const html = fs.readFileSync(path.join(root, 'app/src/main/assets/web/local/key-mapping.html'), 'utf8');
function element() {
    return {
        children: [], attrs: {}, style: {}, value: '',
        set textContent(value) { this.text = value; this.children = []; },
        get textContent() { return this.text; },
        appendChild(child) { this.children.push(child); },
        setAttribute(key, value) { this.attrs[key] = value; },
        getAttribute(key) { return this.attrs[key]; },
        addEventListener(event, handler) { this[event] = handler; },
        scrollIntoView() { this.scrolled = true; }
    };
}
const fields = ['Name', 'Temp', 'Duration', 'Airflow', 'FanSpeed', 'DriverHeat', 'PassengerHeat', 'SteeringHeat'];
const nodes = Object.fromEntries([...fields.map(field => 'kmClimatePreset' + field),
    'kmClimatePresetTitle', 'kmClimatePresetSaveLabel', 'kmClimatePresetCancelBtn',
    'kmQcList', 'kmQcEmpty'].map(id => [id, element()]));
for (const id of Object.keys(nodes)) assert.ok(html.includes('id="' + id + '"'), id);
const field = name => nodes['kmClimatePreset' + name];
const action = body => ({ kind: 'api', id: 'climate_preset', method: 'POST',
    path: '/api/vehicle/climate-preset', body: JSON.stringify(body) });
const original = { id: 'winter', label: 'Winter', icon: 'snow',
    action: action({ temp: 25, durationMinutes: 30, airflowMode: 7, fanLevel: 6,
        driverHeat: 'high', passengerHeat: 'off', steeringHeat: 'on' }) };
const other = { id: 'other', label: 'Other', action: { kind: 'vehicle', action: 'flash' } };
const legacy = { id: 'legacy', label: 'Legacy', action: action({ temp: 20, durationMinutes: 10 }) };
const malformed = { id: 'bad', label: 'Bad', action: { ...action({}), body: '{' } };
let saved = [other, original, legacy, malformed];
let pending = null;
let offline = true;
const posts = [], toasts = [];
const context = {
    document: { getElementById: id => nodes[id] || null, createElement: element },
    BYD: { i18n: { t: key => key }, utils: { toast: msg => toasts.push(msg) } },
    fetch(url, options) {
        assert.equal(url, '/api/quick-controls');
        if (!options) return Promise.resolve({
            headers: { get: () => offline ? '1' : null },
            json: () => Promise.resolve({ success: true, buttons: saved })
        });
        assert.equal(options.method, 'POST');
        const buttons = JSON.parse(options.body).buttons;
        posts.push(buttons);
        assert.equal(pending, null);
        return new Promise(resolve => {
            pending = success => {
                pending = null;
                if (success) saved = buttons;
                resolve({ json: () => Promise.resolve({ success, buttons: saved }) });
            };
        });
    }
};
context.window = context;
vm.runInNewContext(source, context, { filename: 'key-mapping.js' });
const km = context.KM;
const flush = () => new Promise(resolve => setImmediate(resolve));
const edit = index => nodes.kmQcList.children[index].children[1].click();
const values = () => fields.map(name => field(name).value);
const mode = () => field('SaveLabel').getAttribute('data-i18n');

async function run() {
    km.loadQuickControls();
    await flush();
    assert.equal(nodes.kmQcList.children[0].children.length, 2);
    assert.equal(nodes.kmQcList.children[1].children.length, 3);
    edit(1);
    assert.equal(field('Name').value, '');
    assert.match(toasts.at(-1), /Could not read the saved quick controls/);
    offline = false;
    km.loadQuickControls();
    await flush();

    edit(1);
    assert.deepEqual(values(), ['Winter', '25', '30', '7', '6', 'high', 'off', 'on']);
    assert.equal(mode(), 'keymap.save_changes');
    assert.equal(field('Title').scrolled, true);
    assert.equal(field('CancelBtn').style.display, '');
    field('Name').value = 'Unsaved';
    km.cancelClimatePresetEdit();
    assert.deepEqual(values(), ['', '22', '20', '2', 'keep', 'keep', 'keep', 'keep']);
    assert.equal(mode(), 'keymap.climate_preset_save');
    assert.equal(posts.length, 0);

    edit(3);
    assert.equal(toasts.at(-1), 'keymap.climate_preset_edit_invalid');
    edit(2);
    assert.deepEqual(values(), ['Legacy', '20', '10', 'keep', 'keep', 'keep', 'keep', 'keep']);
    km.cancelClimatePresetEdit();

    edit(1);
    field('Temp').value = '32';
    km.saveClimatePreset();
    assert.equal(posts.length, 0);
    field('Temp').value = '21';
    field('Name').value = 'Updated';
    field('Airflow').value = 'keep';
    field('FanSpeed').value = 'keep';
    km.saveClimatePreset();
    km.saveClimatePreset();
    km.cancelClimatePresetEdit();
    assert.equal(posts.length, 1);
    assert.equal(mode(), 'keymap.save_changes');
    assert.deepEqual(posts[0], [other, { ...original, label: 'Updated',
        action: action({ temp: 21, durationMinutes: 30, driverHeat: 'high', passengerHeat: 'off', steeringHeat: 'on' }) },
        legacy, malformed]);
    pending(false);
    await flush();
    assert.equal(mode(), 'keymap.save_changes');
    assert.equal(field('Name').value, 'Updated');
    assert.match(nodes.kmQcList.children[1].children[0].textContent, /^Winter/);
    km.saveClimatePreset();
    pending(true);
    await flush();
    assert.equal(mode(), 'keymap.climate_preset_save');
    assert.equal(saved.length, 4);
    assert.match(nodes.kmQcList.children[1].children[0].textContent, /^Updated/);

    edit(2);
    saved = saved.filter(button => button.id !== 'legacy');
    km.loadQuickControls();
    await flush();
    km.saveClimatePreset();
    assert.equal(posts.length, 2);
    assert.equal(toasts.at(-1), 'keymap.climate_preset_edit_missing');
    km.cancelClimatePresetEdit();
    field('Name').value = 'New';
    km.saveClimatePreset();
    assert.equal(posts.length, 3);
    assert.equal(posts[2].length, 4);
    assert.notEqual(posts[2][3].id, 'legacy');
    assert.equal('steeringHeat' in JSON.parse(posts[2][3].action.body), false);
    pending(true);
    await flush();
    console.log('Climate preset editing regression checks passed');
}
run().catch(error => { console.error(error); process.exitCode = 1; });
