'use strict';

// Run: node app/src/test/js/app_shell_nav_labels_harness.js
// Exercise the shell's actual markup generation and core's i18n hydrator.
// Stop mounting after capturing the markup: no sidebar widgets or API calls.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const web = path.resolve(__dirname, '../../main/assets/web');
const shell = fs.readFileSync(path.join(web, 'shared/app-shell.js'), 'utf8');
const core = fs.readFileSync(path.join(web, 'shared/core.js'), 'utf8');
const end = core.indexOf('BYD.units =');
assert.ok(end > 0, 'i18n module boundary');
const i18n = core.slice(0, end);

function element(attrs, textContent) {
    return {
        children: [], textContent,
        getAttribute: key => attrs[key] == null ? null : attrs[key],
        setAttribute: (key, value) => { attrs[key] = String(value); }
    };
}
function attributes(markup) {
    return Object.fromEntries(Array.from(markup.matchAll(/([\w-]+)="([^"]*)"/g), m => [m[1], m[2]]));
}
function render(native, opts = {}) {
    const stop = new Error('markup captured');
    let html, style;
    const document = {
        readyState: 'complete', documentElement: element({}, ''),
        head: { appendChild(node) { style = node; } },
        addEventListener() {}, querySelectorAll: () => [],
        querySelector: () => ({}),
        getElementById: id => id === 'app-shell-mount' ? {} : null,
        createElement: tag => {
            if (tag === 'style') return {};
            assert.strictEqual(tag, 'aside');
            return { set innerHTML(value) { html = value; throw stop; } };
        }
    };
    const window = { location: { pathname: opts.path || '/trips' } };
    if (native) window.AndroidBridge = {};
    const context = { window, document, navigator: {}, setTimeout() {} };
    if (opts.stored) context.localStorage = { getItem: key => key === 'overdrive.uiMode' ? opts.stored : null };
    try {
        vm.runInNewContext(shell, context, { filename: 'app-shell.js' });
    } catch (e) { if (e !== stop) throw e; }
    assert.ok(html, 'shell markup captured');
    const rows = Array.from(html.matchAll(/<a\b([^>]*class="nav-link[^>]*")([^>]*)>[\s\S]*?<span([^>]*)>([^<]*)<\/span>\s*<\/a>/g), m => {
        const a = attributes(m[1] + m[2]);
        return { href: a.href, link: element(a, ''), label: element(attributes(m[3]), m[4]) };
    });
    assert.ok(rows.length > 20, 'sidebar links captured');
    return Object.assign(rows, { html, style, shell: window.OverdriveAppShell, root: document.documentElement });
}
function catalog(lang) {
    return JSON.parse(fs.readFileSync(path.join(web, 'i18n', lang + '.json'), 'utf8'));
}
async function run() {
    const rows = render(false);
    const trips = rows.find(r => r.href === 'trips.html');
    assert.strictEqual(trips.link.getAttribute('aria-current'), 'page');
    assert.strictEqual(trips.link.getAttribute('aria-label'), 'Trips');
    assert.strictEqual(trips.label.textContent, 'Trips');
    const document = {
        documentElement: element({}, ''), readyState: 'complete',
        querySelectorAll(selector) {
            const attr = selector.slice(1, -1);
            return rows.flatMap(r => [r.link, r.label]).filter(el => el.getAttribute(attr) !== null);
        }
    };
    const window = { BYD: {} };
    vm.runInNewContext(i18n, {
        window, BYD: window.BYD, document, navigator: { language: 'en' }, console,
        fetch: url => Promise.resolve({ ok: true, json: () => Promise.resolve(catalog(url.split('/').pop().replace('.json', ''))) })
    }, { filename: 'core-i18n.js' });
    const t = window.BYD.i18n;
    // No catalog loaded: retain the hard-coded fallback labels.
    t.hydrate(document);
    assert.strictEqual(trips.link.getAttribute('aria-label'), 'Trips');
    await t.setLang('de', { persist: false });
    assert.strictEqual(trips.label.textContent, catalog('de').nav.trips);
    assert.strictEqual(trips.link.getAttribute('aria-label'), trips.label.textContent, 'German accessible name');
    await t.setLang('he', { persist: false });
    assert.strictEqual(trips.link.getAttribute('aria-label'), catalog('he').nav.trips);
    assert.strictEqual(trips.link.getAttribute('aria-label'), trips.label.textContent);
    assert.strictEqual(document.documentElement.getAttribute('dir'), 'rtl');
    await t.setLang('en', { persist: false });
    assert.strictEqual(trips.link.getAttribute('aria-label'), trips.label.textContent);
    assert.strictEqual(document.documentElement.getAttribute('dir'), 'ltr');
    // All navigation names use the same catalog key as their visible label.
    for (const r of rows.concat(render(true))) {
        const key = r.label.getAttribute('data-i18n');
        assert.ok(key, r.href);
        assert.strictEqual(r.link.getAttribute('data-i18n-attr'), 'aria-label:' + key, r.href);
    }
    assert.ok(rows.some(r => r.href === 'sessions.html'));
    assert.ok(!render(true).some(r => r.href === 'sessions.html'));

    // New interface: Simple mode hides the advanced links and the Diagnostics
    // header (all advanced); the current page and its group stay listed.
    const ADVANCED = ['abrp', 'assistant', 'automations', 'daemons', 'key-mapping', 'mqtt', 'network',
        'performance', 'remote-dev-view', 'road-sense', 'widget-builder', 'wireguard'].map(p => p + '.html');
    const flagged = list => list.filter(r => r.link.getAttribute('data-advanced') === '1').map(r => r.href).sort();
    const advancedHeaders = markup => Array.from(markup.matchAll(
        /<div class="nav-group-header" data-advanced="1">[\s\S]*?data-i18n="([^"]+)"/g), m => m[1]);
    assert.deepStrictEqual(flagged(rows), ADVANCED);
    assert.deepStrictEqual(advancedHeaders(rows.html), []);
    assert.ok(rows.some(r => r.href === 'module-faults.html'), 'module faults stays in the nav list');
    assert.deepStrictEqual([...rows.shell.getPages()].filter(p => p.adv).map(p => p.href).sort(), ADVANCED);
    const onPerformance = render(false, { path: '/performance' });
    assert.deepStrictEqual(flagged(onPerformance), ADVANCED.filter(h => h !== 'performance.html'));
    assert.deepStrictEqual(advancedHeaders(onPerformance.html), []);
    // Classic by default: the opt-in switch is off and "Show advanced options" hidden.
    assert.strictEqual(rows.root.getAttribute('data-od-ui'), null);
    assert.strictEqual(rows.shell.uiMode(), '');
    assert.ok(rows.html.includes('id="odUiNew" aria-label'));
    assert.ok(rows.html.includes('<label class="nav-link od-ui-row" hidden>'));
    // A cached Simple choice is stamped before first paint in a browser.
    const simple = render(false, { stored: 'simple' });
    assert.ok(simple.some(r => r.href === 'module-faults.html'),
        'module faults visible in Simple (not advanced)');
    assert.strictEqual(simple.root.getAttribute('data-od-ui'), 'simple');
    assert.strictEqual(simple.shell.uiMode(), 'simple');
    assert.ok(simple.html.includes('id="odUiNew" checked'));
    assert.ok(simple.html.includes('id="odUiAdv" aria-label'));
    assert.ok(!simple.html.includes('od-ui-row" hidden'));
    // The "Back to classic" strip shows only in the new interface, fixed under the top bar.
    assert.ok(simple.style.textContent.includes('.od-ui-strip,.od-ui-gap{display:none}'));
    assert.ok(simple.style.textContent.includes('.od-ui-strip{position:fixed;top:var(--od-bar-h,0px)'));
    // It goes before <main> (outside a loading settings page's inert lock), its gap after
    // the bars; a click goes classic, then saves the choice.
    const calls = [], made = [], el = cls => ({ className: cls, classList: { contains: c => c === cls } });
    const bar = Object.assign(el('mobile-header'), { nextElementSibling: el('page-body') });
    const main = { firstElementChild: bar, insertBefore: (n, ref) => calls.push(['main', n.className, ref.className]),
        parentNode: { insertBefore: (n, ref) => calls.push(['layout', n.className, ref === main]) } };
    const createElement = () => { const n = { set innerHTML(v) { n.lastChild = { addEventListener: (t, f) => { n.click = f; } }; } }; made.push(n); return n; };
    vm.runInNewContext(shell.slice(shell.indexOf('function mountStrip()'), shell.indexOf('function wireUiRows(')) + 'mountStrip();', {
        document: { querySelector: () => main, createElement }, uiAdv: false, i18nText: (k, f) => f, syncHeaderHeight() {},
        applyUi: (on, adv) => calls.push(['applyUi', on, adv]), saveUi: patch => calls.push(['saveUi', JSON.stringify(patch)]) });
    made[0].click();
    assert.deepStrictEqual(calls, [['main', 'od-ui-gap', 'page-body'], ['layout', 'od-ui-strip', true],
        ['applyUi', false, false], ['saveUi', '{"newInterface":false}']]);
    assert.strictEqual(render(false, { stored: 'bogus' }).root.getAttribute('data-od-ui'), null);
    // The car app stamps the cached mode for its strip, but has no switch rows (its native rail is the menu).
    const car = render(true, { stored: 'simple' });
    assert.strictEqual(car.root.getAttribute('data-od-ui'), 'simple');
    assert.strictEqual(car.shell.uiMode(), 'simple');
    assert.ok(!car.html.includes('od-ui-row'));
    assert.strictEqual(render(true).root.getAttribute('data-od-ui'), null);
    // Car only: the button 64px clear of both edges, a 48px hit area without pointer:coarse, the stuck tabs below it.
    const C = 'html[data-od-ui][data-android-embed="1"] ';
    assert.ok(car.style.textContent.includes(C + '.od-ui-strip{padding:0 58px}'));
    assert.ok(car.style.textContent.includes(C + '.od-ui-strip>button::after{content:"";position:absolute;left:0;right:0;top:-2px;bottom:-18px}'));
    assert.ok(car.style.textContent.includes(C + 'body.ot-tabs-on .bottom-tabs.is-inflow{top:48px}'));
    assert.ok(shell.includes("if (inCarApp()) window.addEventListener('overdrive:resume', syncUi);"));
    // The on-page Advanced switch: only where a page places its slot, same setting as the menu's.
    const here = [], input = { addEventListener: (t, f) => { input.flip = f; } };
    const slot = { querySelector: () => input };
    const mountHere = found => vm.runInNewContext(shell.slice(shell.indexOf('function mountAdvancedHere()'),
        shell.indexOf('// "Custom settings active" (#1944 D3)')) + 'mountAdvancedHere();', {
        document: { querySelector: sel => sel === '[data-od-advanced-slot]' ? found : null }, uiAdv: false,
        i18nText: (k, f) => f,
        applyUi: (on, adv) => here.push(['applyUi', on, adv]), saveUi: patch => here.push(['saveUi', JSON.stringify(patch)]) });
    mountHere(null);
    mountHere(slot);
    assert.ok(slot.innerHTML.includes('<span data-i18n="ui_mode.show_advanced">Show advanced options</span>'));
    assert.ok(slot.innerHTML.includes('id="odAdvHere" aria-label="Show advanced options"'));
    input.checked = true;
    input.flip();
    assert.deepStrictEqual(here, [['applyUi', true, true], ['saveUi', '{"advanced":true}']]);
    assert.ok(simple.style.textContent.includes('.od-adv-tile{display:none}'));
    assert.ok(fs.readFileSync(path.join(web, 'local/recording.html'), 'utf8').includes('<div data-od-advanced-slot></div>'));
    // A reply older than a save is dropped, a confirmed save no longer mutes later syncs (the car
    // re-reads on resume), and the car's native rail is told after each saved or applied change.
    const replies = [], applied = [], natives = [], tick = () => new Promise(r => setImmediate(r));
    const ui = { uiGen: 0, uiMode: '', uiAdv: false, embeddedInNativeApp: true,
        AndroidBridge: { syncUiMode: () => natives.push('sync') },
        applyUi: (on, adv) => { applied.push([on, adv]); ui.uiMode = on ? 'on' : ''; ui.uiAdv = adv; },
        fetch: () => new Promise(res => replies.push(j => res({ ok: true, json: () => j }))) };
    const api = vm.runInNewContext(shell.slice(shell.indexOf('function syncUi()'), shell.indexOf('// "Back to classic" strip'))
        + '({ syncUi: syncUi, saveUi: saveUi })', ui);
    api.syncUi();
    ui.uiMode = 'on';
    api.saveUi({ newInterface: true });
    replies[0]({ newInterface: false });
    replies[1]({ newInterface: true });
    await tick();
    assert.deepStrictEqual([applied, natives], [[], ['sync']]);
    api.syncUi();
    replies[2]({ newInterface: true, advanced: true });
    await tick();
    assert.deepStrictEqual([applied, natives], [[[true, true]], ['sync', 'sync']]);
    console.log('app_shell_nav_labels_harness: all assertions passed');
}
run().catch(e => { console.error(e); process.exitCode = 1; });
