const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const script = fs.readFileSync(path.resolve(__dirname, '../../main/assets/web/shared/send-logs.js'), 'utf8');

function harness() {
    const elements = {};
    for (const id of ['logLevelSection', 'logLevelSelect', 'logLevelNote', 'logLevelStatus']) {
        elements[id] = { hidden: true, disabled: true, value: '', textContent: '',
            addEventListener(name, fn) { this[name] = fn; } };
    }
    const requests = [];
    const document = { hidden: false, readyState: 'loading',
        getElementById: id => elements[id],
        addEventListener(name, fn) { this[name] = fn; } };
    vm.runInNewContext(script, {
        document, window: { addEventListener() {} },
        setInterval() { assert.fail("log detail must not poll"); },
        fetch(url, options) {
            if (url === '/api/logs/available') {
                return Promise.resolve({ json: () => Promise.resolve({ daemons: [] }) });
            }
            return new Promise(resolve => requests.push({ url, options, resolve }));
        }
    });
    document.DOMContentLoaded();
    return { elements, requests, document };
}

const flush = () => new Promise(resolve => setImmediate(resolve));
async function reply(h, data, ok = true) {
    const req = h.requests.shift();
    assert.ok(req, 'expected a request');
    req.resolve({ ok, status: ok ? 200 : 500, json: () => Promise.resolve(data) });
    await flush();
}

(async () => {
    const h = harness();
    const select = h.elements.logLevelSelect;
    const status = h.elements.logLevelStatus;
    assert.equal(select.disabled, true);
    assert.equal(h.requests[0].url, '/api/logs/level');
    assert.equal(h.requests[0].options.method, 'GET');
    await reply(h, { success: true, savedLevel: 'WARN', minLevel: 'INFO', writable: true });
    assert.equal(select.value, 'WARN', 'persisted preference wins over live daemon level');
    assert.equal(h.elements.logLevelSection.hidden, false);
    assert.equal(select.disabled, false);

    select.value = 'DEBUG';
    select.change();
    assert.equal(select.disabled, true);
    assert.equal(h.requests[0].options.method, 'POST');
    assert.deepEqual(JSON.parse(h.requests[0].options.body), { minLevel: 'DEBUG' });
    h.document.hidden = true;
    h.document.visibilitychange();
    h.document.hidden = false;
    h.document.visibilitychange();
    assert.equal(h.requests.length, 1, 'visibility refresh cannot overlap a write');
    await reply(h, { success: true, minLevel: 'DEBUG' });
    await reply(h, { success: true, savedLevel: 'DEBUG', writable: true });
    assert.match(h.elements.logLevelNote.textContent, /older log history/);

    select.value = 'ERROR';
    select.change();
    await reply(h, { success: false }, false);
    assert.equal(select.value, 'DEBUG', 'failure restores last confirmed value');
    assert.equal(select.disabled, true);
    assert.match(status.textContent, /Could not save/);

    h.document.hidden = true;
    h.document.visibilitychange();
    assert.equal(h.requests.length, 0, 'hidden page does not refresh');
    h.document.hidden = false;
    h.document.visibilitychange();
    await reply(h, { success: true, savedLevel: 'INFO', writable: false });
    assert.equal(select.value, 'INFO', 'refresh sees a native change');
    assert.equal(select.disabled, true);
    select.value = 'WARN';
    select.change();
    assert.equal(h.requests.length, 0, 'read-only state cannot write');
    assert.equal(select.value, 'INFO');

    h.document.hidden = true;
    h.document.visibilitychange();
    assert.equal(h.requests.length, 0);
    h.document.hidden = false;
    h.document.visibilitychange();
    await reply(h, { success: true, minLevel: 'INFO' });
    assert.equal(select.disabled, true, 'older daemon without permission field is read-only');

    const old = harness();
    await reply(old, { success: false }, false);
    assert.equal(old.elements.logLevelSection.hidden, true, 'unsupported endpoint stays hidden');
    console.log('log level harness: OK');
})().catch(error => { console.error(error); process.exitCode = 1; });
