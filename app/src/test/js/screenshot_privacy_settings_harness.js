const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const script = fs.readFileSync(path.resolve(__dirname,
    '../../main/assets/web/shared/screenshot-privacy-settings.js'), 'utf8');

function harness(byd) {
    const elements = {};
    for (const id of ['screenshotPrivacySection', 'screenshotPrivacyToggle', 'screenshotPrivacyStatus']) {
        elements[id] = { hidden: true, disabled: true, checked: false, textContent: '',
            addEventListener(name, fn) { this[name] = fn; } };
    }
    const requests = [], masks = [];
    const document = { hidden: false, readyState: 'loading',
        getElementById: id => elements[id],
        addEventListener(name, fn) { this[name] = fn; } };
    vm.runInNewContext(script, {
        document,
        window: { BYD: byd === undefined ? { screenshotPrivacy: { setEnabled: enabled => masks.push(enabled) } } : byd },
        setInterval() { assert.fail('setting must not poll'); },
        setTimeout() { assert.fail('setting must not schedule a timer'); },
        fetch(url, options) {
            return new Promise(resolve => requests.push({ url, options, resolve }));
        }
    });
    document.DOMContentLoaded();
    return { elements, requests, masks, document };
}

const flush = () => new Promise(resolve => setImmediate(resolve));
async function reply(h, data, { ok = true, offline = false } = {}) {
    const req = h.requests.shift();
    assert.ok(req);
    req.resolve({ ok, headers: { get: () => offline ? 'old' : null },
        json: () => Promise.resolve(data) });
    await flush();
}

(async () => {
    const h = harness();
    const toggle = h.elements.screenshotPrivacyToggle;
    assert.equal(toggle.disabled, true);
    assert.equal(h.requests[0].url, '/api/settings/screenshot-privacy');
    assert.equal(h.requests[0].options.method, 'GET');
    await reply(h, { success: true, enabled: true, writable: true });
    assert.equal(toggle.checked, true);
    assert.equal(toggle.disabled, false);
    assert.equal(h.elements.screenshotPrivacySection.hidden, false);
    assert.deepEqual(h.masks, [true]);

    toggle.checked = false;
    toggle.change();
    assert.equal(toggle.disabled, true);
    assert.equal(h.requests[0].options.method, 'POST');
    assert.deepEqual(JSON.parse(h.requests[0].options.body), { enabled: false });
    h.document.visibilitychange();
    assert.equal(h.requests.length, 1, 'read cannot overtake write');
    await reply(h, { success: true, enabled: false });
    assert.equal(toggle.checked, false);
    assert.deepEqual(h.masks, [true, false]);

    h.document.visibilitychange();
    await reply(h, { success: true, enabled: true, writable: true });
    assert.equal(toggle.checked, true, 'native change is reflected on refresh');

    toggle.checked = false;
    toggle.change();
    await reply(h, { success: false }, { ok: false });
    assert.equal(toggle.checked, true, 'failed save rolls back');
    assert.equal(toggle.disabled, true);
    assert.match(h.elements.screenshotPrivacyStatus.textContent, /Could not save/);

    h.document.visibilitychange();
    await reply(h, { success: true, enabled: false, writable: true }, { offline: true });
    assert.equal(toggle.checked, true, 'offline copy must not replace live state');
    assert.equal(toggle.disabled, true);

    h.document.visibilitychange();
    await reply(h, { success: true, enabled: true, writable: false });
    assert.equal(toggle.disabled, true);
    toggle.checked = false;
    toggle.change();
    assert.equal(toggle.checked, true);
    assert.equal(h.requests.length, 0, 'read-only cannot write');

    h.document.hidden = true;
    h.document.visibilitychange();
    assert.equal(h.requests.length, 0);
    h.document.hidden = false;
    h.document.visibilitychange();
    await reply(h, { success: true, enabled: false, writable: true });
    assert.equal(toggle.disabled, false);
    assert.equal(toggle.checked, false);

    assert.ok(!script.includes('?.'), 'old WebViews cannot parse optional chaining');
    const old = harness();
    await reply(old, {}, { ok: false });
    assert.equal(old.elements.screenshotPrivacySection.hidden, true);
    const noHelpers = harness(null);
    await reply(noHelpers, { success: true, enabled: true, writable: false });
    assert.equal(noHelpers.elements.screenshotPrivacyToggle.checked, true);
    assert.match(noHelpers.elements.screenshotPrivacyStatus.textContent, /read-only/);
    console.log('screenshot privacy settings harness: OK');
})().catch(error => { console.error(error); process.exitCode = 1; });
