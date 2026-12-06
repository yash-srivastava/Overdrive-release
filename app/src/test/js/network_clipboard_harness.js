// Standalone regression harness: node app/src/test/js/network_clipboard_harness.js
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const source = fs.readFileSync(path.join(__dirname, '../../main/assets/web/shared/network.js'), 'utf8');

async function main() {
    const toasts = [], children = [];
    const navigator = {};
    const document = {
        createElement: () => ({ select() {} }),
        body: {
            appendChild: el => children.push(el),
            removeChild: el => assert.strictEqual(children.pop(), el)
        },
        execCommand: () => true
    };
    const page = vm.runInNewContext(source + '\nNetworkPage;', {
        navigator, document,
        BYD: { core: { toast: (message, type) => toasts.push(type) } }
    });
    page._ssid = 'test-network';
    let finish;
    navigator.clipboard = { writeText: value => {
        assert.strictEqual(value, 'test-network');
        return new Promise(resolve => { finish = resolve; });
    } };
    const pending = page.copyCred('ssid');
    assert.deepStrictEqual(toasts, []);
    finish();
    await pending;
    navigator.clipboard.writeText = () => Promise.reject(new Error('Denied'));
    await page.copyCred('ssid');
    delete navigator.clipboard;
    await page.copyCred('ssid');
    document.execCommand = () => false;
    await page.copyCred('ssid');
    document.execCommand = () => { throw new Error('Unavailable'); };
    await page.copyCred('ssid');
    await page.copyCred('password'); // empty credential does nothing
    assert.deepStrictEqual(toasts, ['success', 'error', 'success', 'error', 'error']);
    assert.strictEqual(children.length, 0);
    console.log('Network clipboard: all scenarios passed');
}
main().catch(error => { console.error(error); process.exitCode = 1; });
