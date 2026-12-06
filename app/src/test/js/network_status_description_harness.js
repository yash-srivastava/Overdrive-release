// Standalone regression harness: node app/src/test/js/network_status_description_harness.js
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const source = fs.readFileSync(path.join(__dirname,
    '../../main/assets/web/shared/network.js'), 'utf8');
const fallback = "Turns the head unit into a WiFi access point that shares the built-in SIM's internet.";

async function main() {
    let status;
    let translated = 'Localized hotspot description';
    const desc = { textContent: translated };
    const badge = { textContent: '' };
    const toggle = { checked: false };
    const warning = { style: { display: 'none' } };
    const cap = { value: '', addEventListener: (name, handler) => { cap.edit = handler; } };
    const proxyDesc = { textContent: '' };
    const tunnelDesc = { textContent: '' };
    const elements = { hsStateDesc: desc, hsStateBadge: badge, hsEnabled: toggle, hsWarn: warning, hsCap: cap,
        hsProxyClientsDesc: proxyDesc, hsClientTunnelDesc: tunnelDesc };
    const context = vm.createContext({
        BYD: { i18n: { t: key => key === 'network.enable_desc' && translated ? translated
            : key === 'network.client_tunnel_desc_fmt' ? 'Tunnel {tp} / {rp}' : key },
            units: { size: (v, unit, d) => v.toFixed(d) + ' ' + unit } },
        performance: { now: () => 1000 },
        setInterval: () => 1,
        document: {
            hidden: false,
            activeElement: cap,
            addEventListener: () => {},
            getElementById: id => elements[id] || null
        },
        fetch: async url => {
            assert.strictEqual(url, '/api/hotspot');
            return { ok: true, json: async () => ({ success: true, status }) };
        },
        console
    });
    const page = vm.runInContext(source + '\nNetworkPage;', context);

    async function check(snapshot, expectedBadge, expectedDesc, message) {
        status = snapshot;
        await page.refresh();
        assert.strictEqual(badge.textContent, expectedBadge, message + ': badge');
        assert.strictEqual(desc.textContent, expectedDesc, message + ': description');
    }

    await check({ enabled: false }, 'Off', translated, 'initial normal state');
    assert.strictEqual(page._seeded, false, 'focused untouched input must not be marked hydrated');
    context.document.activeElement = null;
    await check({ enabled: false, dataCapMb: 256 }, 'Off', translated, 'hydrate after blur');
    assert.strictEqual(cap.value, '256');
    page._seeded = false;
    tunnelDesc.textContent = 'English HTML default';
    page.init();
    assert.strictEqual(tunnelDesc.textContent, 'Tunnel 8122 / 8121', 'init localizes the tunnel hint before any reply');
    cap.value = '512';
    cap.edit();
    await new Promise(resolve => setImmediate(resolve));
    await check({ enabled: false, dataCapMb: 256 }, 'Off', translated, 'preserve edit before hydration');
    assert.strictEqual(cap.value, '512');
    await check({ enabled: false, lastError: 'start failed' }, 'Off', 'start failed', 'current error');
    await check({ enabled: false, lastError: 'data limit reached' }, 'Off', 'data limit reached', 'updated error');
    await check({ enabled: false, transitioning: true, lastError: '' }, 'Starting…', translated, 'retry clears error');
    await check({ enabled: false, lastError: 'start failed' }, 'Off', 'start failed', 'retry fails');
    await check({ enabled: true, lastError: 'start failed' }, 'On', translated, 'enabled ignores old error');
    await check({ enabled: false, lastError: 'access point failed' }, 'Off', 'access point failed', 'new error');
    await check({ enabled: false, lastError: '' }, 'Off', translated, 'off without error restores description');
    translated = 'Updated locale description';
    await check({ enabled: false }, 'Off', translated, 'current locale used');
    translated = '';
    await check({ enabled: true }, 'On', fallback, 'missing translation uses English fallback');

    await check({ enabled: true, gateway: '192.168.43.1', relayPort: 8123 }, 'On', fallback, 'gateway available');
    assert.match(proxyDesc.textContent, /192\.168\.43\.1/);
    assert.match(proxyDesc.textContent, /8123/);
    assert.strictEqual(tunnelDesc.textContent, 'Tunnel 8122 / 8123', 'reply ports replace the defaults');
    await check({ enabled: false }, 'Off', fallback, 'gateway gone');
    assert.doesNotMatch(proxyDesc.textContent, /192\.168\.43\.1|8123/);
    assert.match(proxyDesc.textContent, /hostname and port/);
    await check({ enabled: true, gateway: '192.168.50.1' }, 'On', fallback, 'gateway changed');
    assert.match(proxyDesc.textContent, /192\.168\.50\.1/);
    const actions = [];
    page.post = path => actions.push(path);
    page.saveSettings = body => actions.push(body.warnAck);
    await page.refresh();
    await check({ enabled: false, warnAck: false }, 'Off', fallback, 'before confirmation');
    toggle.checked = true;
    page.onToggle();
    assert.strictEqual(warning.style.display, 'block');
    await page.refresh();
    assert.strictEqual(toggle.checked, true, 'poll must preserve pending confirmation');
    toggle.checked = false;
    page.onToggle();
    assert.strictEqual(warning.style.display, 'none');
    page.acceptWarn();
    assert.deepStrictEqual(actions, [], 'cancelled warning must not enable or disable the hotspot');

    toggle.checked = true;
    page.onToggle();
    page.acceptWarn();
    assert.deepStrictEqual(actions, [true, '/api/hotspot/enable']);
    page.acceptWarn();
    assert.strictEqual(actions.length, 2, 'confirmation must not submit twice');

    toggle.checked = true;
    page.onToggle();
    await check({ enabled: true }, 'On', fallback, 'hotspot enabled elsewhere');
    assert.strictEqual(warning.style.display, 'none');
    page.acceptWarn();
    assert.strictEqual(actions.length, 2, 'obsolete warning must not submit');
    console.log('Network status description and confirmation: all scenarios passed');
}

main().catch(error => { console.error(error); process.exitCode = 1; });
