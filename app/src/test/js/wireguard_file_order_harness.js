// Standalone regression harness: node app/src/test/js/wireguard_file_order_harness.js
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const source = fs.readFileSync(path.join(__dirname, '../../main/assets/web/shared/wireguard.js'), 'utf8');
const readers = [], requests = [];
const config = { value: '', addEventListener: (name, handler) => { config.edit = handler; } };
const error = { textContent: '', style: {} };
class FileReader {
    readAsText(file) { readers.push(this); }
    complete(text) { this.result = text; this.onload(); }
}
const page = vm.runInNewContext(source + '\nWG;', {
    FileReader, window: {}, setInterval: () => 1,
    document: { getElementById: id => ({ wgConfig: config, wgError: error })[id] },
    fetch: (url, options) => new Promise(resolve => requests.push({ url, options, resolve }))
});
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
    config.value = 'new manual edit';
    config.edit();
    requests[1].resolve({ json: async () => ({ success: true }) });
    await firstSave;
    assert.strictEqual(config.value, 'new manual edit');

    const secondSave = page.save();
    const nextFile = pick();
    nextFile.complete('new file');
    requests[2].resolve({ json: async () => ({ success: true }) });
    await secondSave;
    assert.strictEqual(config.value, 'new file');

    const unchangedSave = page.save();
    requests[3].resolve({ json: async () => ({ success: true }) });
    await unchangedSave;
    assert.strictEqual(config.value, '');
    console.log('WireGuard file ordering and save edits: all scenarios passed');
}
main().catch(error => { console.error(error); process.exitCode = 1; });
