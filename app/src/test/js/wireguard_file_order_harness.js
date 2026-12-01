// Standalone regression harness: node app/src/test/js/wireguard_file_order_harness.js
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const source = fs.readFileSync(path.join(__dirname, '../../main/assets/web/shared/wireguard.js'), 'utf8');
const readers = [], requests = [];
const config = { value: '', addEventListener: (name, handler) => { config.edit = handler; } };
const error = { textContent: '', style: {} };
const saveButton = {}, deleteButton = { style: {} };
const dot = {}, state = {}, detail = {};
class FileReader {
    readAsText(file) { readers.push(this); }
    complete(text) { this.result = text; this.onload(); }
}
const page = vm.runInNewContext(source + '\nWG;', {
    FileReader, window: { confirm: () => true }, setInterval: () => 1,
    document: { getElementById: id => ({ wgConfig: config, wgError: error, wgSaveBtn: saveButton, wgDeleteBtn: deleteButton, wgDot: dot, wgState: state, wgDetail: detail })[id] },
    fetch: (url, options) => new Promise(resolve => requests.push({ url, options, resolve }))
});
const live = { configured: true, running: true, expose_dashboard: true,
    status: { addresses: ['10.8.0.2/32', 'fd00::2/128'], expose: [8080] } };
page.render(live);
assert.match(detail.textContent, /Dashboard: http:\/\/10\.8\.0\.2:8080, http:\/\/\[fd00::2\]:8080/);
page.render({ ...live, status: { ...live.status, expose: [80] } });
assert.match(detail.textContent, /Dashboard: http:\/\/10\.8\.0\.2, http:\/\/\[fd00::2\]$/);
for (const unavailable of [null, { ...live, running: false },
    { ...live, expose_dashboard: false }, { ...live, configured: false },
    { ...live, status: { ...live.status, expose: [] } },
    { ...live, status: { ...live.status, expose: [0] } },
    { ...live, status: { ...live.status, addresses: [] } }]) {
    page.render(unavailable);
    assert.doesNotMatch(detail.textContent, /Dashboard:/);
}
page.init();
function pick(size = 20) {
    const input = { files: [{ size }], value: 'selected.conf' };
    page.onFile(input);
    assert.strictEqual(input.value, '');
    return readers[readers.length - 1];
}
const first = pick(), second = pick();
second.complete('second');
first.complete('first');
assert.strictEqual(config.value, 'second');
const stale = pick();
config.value = 'manual edit';
config.edit();
stale.complete('old file');
assert.strictEqual(config.value, 'manual edit');
const oldError = pick();
pick(page.MAX_BYTES + 1);
const oversizeMessage = error.textContent;
assert.ok(oversizeMessage);
oldError.onerror();
assert.strictEqual(error.textContent, oversizeMessage);
const currentError = pick();
currentError.onerror();
assert.match(error.textContent, /Could not read/);
const finalRead = pick();
page.save();
assert.strictEqual(requests.length, 1); // only initial status request
assert.match(error.textContent, /Loading/);
finalRead.complete('latest file');

async function main() {
    const firstSave = page.save();
    assert.strictEqual(requests.length, 2);
    assert.strictEqual(JSON.parse(requests[1].options.body).config, 'latest file');
    assert.strictEqual(saveButton.disabled, true);
    assert.strictEqual(deleteButton.disabled, true);
    page.remove();
    assert.strictEqual(requests.length, 2, 'delete must not race the save');
    config.value = 'new manual edit';
    config.edit();
    requests[1].resolve({ ok: true, json: async () => ({ success: true }) });
    await firstSave;
    assert.strictEqual(config.value, 'new manual edit');

    const secondSave = page.save();
    const nextFile = pick();
    nextFile.complete('new file');
    requests[2].resolve({ ok: true, json: async () => ({ success: true }) });
    await secondSave;
    assert.strictEqual(config.value, 'new file');

    const unchangedSave = page.save();
    requests[3].resolve({ ok: true, json: async () => ({ success: true }) });
    await unchangedSave;
    assert.strictEqual(config.value, '');
    assert.strictEqual(saveButton.disabled, false);
    const deletion = page.remove();
    assert.strictEqual(requests[4].options.method, 'DELETE');
    assert.strictEqual(saveButton.disabled, true);
    config.value = 'replacement';
    page.save();
    page.remove();
    assert.strictEqual(requests.length, 5, 'no overlapping config writes');
    requests[4].resolve({ ok: true, json: async () => ({ success: false }) });
    await deletion;
    assert.strictEqual(saveButton.disabled, false);
    assert.strictEqual(deleteButton.disabled, false);
    const retry = page.save();
    assert.strictEqual(requests.length, 6);
    requests[5].resolve({ ok: true, json: async () => ({ success: true }) });
    await retry;
    config.value = 'unsaved config';
    const httpFailedSave = page.save();
    requests[6].resolve({ ok: false, json: async () => ({ success: true, error: 'Rejected' }) });
    await httpFailedSave;
    assert.strictEqual(config.value, 'unsaved config');
    assert.strictEqual(error.textContent, 'Rejected');
    assert.strictEqual(saveButton.disabled, false);
    const toasts = [];
    page.toast = (message, type) => toasts.push(type);
    const httpFailedDelete = page.remove();
    requests[7].resolve({ ok: false, json: async () => ({ success: true }) });
    await httpFailedDelete;
    assert.deepStrictEqual(toasts, ['error']);
    assert.strictEqual(deleteButton.disabled, false);
    console.log('WireGuard file ordering and save edits: all scenarios passed');
}
main().catch(error => { console.error(error); process.exitCode = 1; });
