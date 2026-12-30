'use strict';

// Run with: node app/src/test/js/service_mode_preset_apps_harness.js
// Executes the real Service Mode page script against a fake page and a fake daemon. A start may only hide apps the
// page showed as selected: the last visit's apps (the preset) count only once the app list has loaded, and only
// those still in it. Also: the owner-PIN note next to the exit combo, and what a hidden visit's status shows.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const scriptPath = path.resolve(__dirname, '../../main/assets/web/shared/service-mode.js');
const source = fs.readFileSync(scriptPath, 'utf8');

function fakeElement(tag) {
    const classes = new Set();
    const handlers = {};
    const attributes = {};
    const element = {
        tagName: String(tag || 'div').toUpperCase(),
        children: [],
        hidden: false, checked: false, disabled: false, value: '', min: '', id: '',
        style: {},
        _text: '',
        get className() { return Array.from(classes).join(' '); },
        set className(value) {
            classes.clear();
            String(value).split(/\s+/).filter(Boolean).forEach(name => classes.add(name));
        },
        get textContent() { return this._text + this.children.map(child => child.textContent).join(''); },
        set textContent(value) { this._text = String(value); this.children = []; },
        classList: {
            add: name => classes.add(name),
            remove: name => classes.delete(name),
            contains: name => classes.has(name),
            toggle: (name, force) => {
                const on = force === undefined ? !classes.has(name) : !!force;
                if (on) classes.add(name); else classes.delete(name);
                return on;
            }
        },
        appendChild(child) { this.children.push(child); return child; },
        setAttribute(name, value) { attributes[name] = String(value); },
        getAttribute(name) { return name in attributes ? attributes[name] : null; },
        addEventListener(type, handler) { (handlers[type] = handlers[type] || []).push(handler); },
        dispatch(type) { (handlers[type] || []).forEach(handler => handler({ type: type, target: element })); },
        querySelector(selector) { return this.querySelectorAll(selector)[0] || null; },
        querySelectorAll(selector) {
            const found = [];
            const visit = node => node.children.forEach(child => {
                if (matches(child, selector)) found.push(child);
                visit(child);
            });
            visit(this);
            return found;
        }
    };
    return element;
}

// Enough selectors for the page: ".class", and "input[data-package]:checked".
function matches(element, selector) {
    if (selector.charAt(0) === '.') return element.classList.contains(selector.slice(1));
    if (selector === 'input[data-package]:checked') {
        return element.tagName === 'INPUT' && element.getAttribute('data-package') !== null && element.checked;
    }
    return false;
}

const PAGE_IDS = ['smHero', 'smStatusBadge', 'smStatusTitle', 'smStatusMeta', 'smStats', 'smStatApps',
    'smStatFeatures', 'smActiveCard', 'smActiveDetails', 'smRestoreError', 'smRecoveryHint', 'smEndActions',
    'smEndDesc', 'smEndDescHidden', 'smEndButton', 'smSetup', 'smStartBar', 'smStartButton', 'smEndDate', 'smApps',
    'smRefreshApps', 'smHideCard', 'smHideToggleRow', 'smHideOverDrive', 'smHideOptions', 'smKeepDashcam',
    'smKeepCabinAudio', 'smKeepAlerts', 'smExitCombo', 'smComboEdit', 'smComboEditor', 'smComboDraft', 'smComboKey',
    'smComboAdd', 'smComboUndo', 'smComboDefault', 'smComboSave', 'smComboCancel', 'smComboPinNote', 'smStillVisible',
    'smFeaturesHiddenNote', 'smPauseAutomations', 'smPauseKeymap', 'smPauseProximity', 'smPauseRoadSense',
    'smPauseRearView', 'smPauseWidgets', 'smPauseSeatPositions', 'smPauseDashcam', 'smPauseVehicleAssistance',
    'smPauseDeterrence', 'smPauseRemoteCommunication', 'smPauseVoiceAssistant', 'smPauseNavigation',
    'smPauseUpdates', 'smPauseHotspotAutostart'];

async function loadPage(appsAnswer, preset, options) {
    const given = options || {};
    const elements = new Map();
    PAGE_IDS.forEach(id => {
        const element = fakeElement(/^smPause|^smKeep|^smHideOverDrive$/.test(id) ? 'input' : 'div');
        element.id = id;
        elements.set(id, element);
    });
    ['smRestoreError', 'smRecoveryHint'].forEach(id => {
        const note = fakeElement('div');
        note.className = 'info-note';
        elements.get(id).appendChild(note);
    });
    const posted = [];
    const loaded = [];
    const fetch = async (url, options) => {
        const method = (options && options.method) || 'GET';
        if (method === 'POST') posted.push({ url: url, body: JSON.parse(options.body || '{}') });
        let status = 200;
        let body = { success: true };
        if (url === '/api/service-mode/status') {
            body = given.status || { success: true, enabled: false, active: false, restoring: false, hidden: false,
                hiddenPackages: [], disabledFeatures: [], lastError: '', serverLocalDate: '2026-12-16' };
        } else if (url === '/api/service-mode/preset' && method === 'GET') {
            body = { success: true, preset: preset };
            if ('ownerPin' in given) body.ownerPin = given.ownerPin;
        } else if (url === '/api/service-mode/apps') {
            loaded.push('apps');
            if (appsAnswer === 'fail') {
                status = 500;
                body = { success: false, error: 'Package manager not ready' };
            } else {
                body = { success: true, apps: appsAnswer };
            }
        }
        return { ok: status < 400, status: status, json: async () => body };
    };
    const ready = [];
    const toasts = [];
    const window = {
        setTimeout: (fn, ms) => setTimeout(fn, ms),
        clearTimeout: id => clearTimeout(id),
        setInterval: () => 0,
        clearInterval: () => {},
        BYD: {
            i18n: { t: key => key, onChange: () => {} },
            core: { toast: (text, type) => toasts.push(type + ': ' + text) },
            utils: { confirmDialog: () => Promise.resolve(true) }
        }
    };
    const document = {
        documentElement: { lang: 'en' },
        getElementById: id => elements.get(id) || null,
        createElement: tag => fakeElement(tag),
        createTextNode: text => {
            const node = fakeElement('#text');
            node.textContent = text;
            return node;
        },
        addEventListener: (type, handler) => { if (type === 'DOMContentLoaded') ready.push(handler); }
    };
    window.document = document;
    const context = vm.createContext({ window: window, document: document, fetch: fetch, BYD: window.BYD,
        console: console, setTimeout: setTimeout, clearTimeout: clearTimeout });
    vm.runInContext(source, context, { filename: scriptPath });
    assert.strictEqual(ready.length, 1, 'the page starts itself on DOMContentLoaded');
    ready[0]();
    await new Promise(resolve => setTimeout(resolve, 50));
    assert.deepStrictEqual(loaded, ['apps'], 'the app list was asked for');
    return { elements: elements, posted: posted, toasts: toasts };
}

async function runPage(appsAnswer, preset, options) {
    const page = await loadPage(appsAnswer, preset, options);
    const elements = page.elements;
    const posted = page.posted;
    const toasts = page.toasts;
    elements.get('smStartButton').dispatch('click');
    await new Promise(resolve => setTimeout(resolve, 50));
    const start = posted.filter(request => request.url === '/api/service-mode/start');
    assert.strictEqual(start.length, 1, 'one start was sent: ' + JSON.stringify(posted) + ' ' + toasts.join(' | '));
    return { start: start[0].body, elements: elements };
}

(async () => {
    const preset = { hidden: false, keep: { dashcam: true, cabin_audio: false, alerts: true },
        hiddenPackages: ['com.example.music', 'com.example.gone'], disabledFeatures: ['keymap'], days: 7,
        exitKeys: [87, 87, 87, 88, 88, 88] };

    // The list failed to load: nothing was shown selected, so nothing is hidden.
    const failed = await runPage('fail', preset);
    assert.deepStrictEqual(failed.start.hiddenPackages, [],
        'a start without a loaded list must not hide the last visit\'s apps');
    assert.deepStrictEqual(failed.start.disabledFeatures, ['keymap']);

    // The list loaded: the last visit's apps that are still listed show selected and are sent; a gone one is not.
    const listed = await runPage([{ package: 'com.example.music', label: 'Music' },
        { package: 'com.example.nav', label: 'Navigation' }], preset);
    assert.deepStrictEqual(listed.start.hiddenPackages, ['com.example.music']);
    const shown = listed.elements.get('smApps').querySelectorAll('input[data-package]:checked')
        .map(input => input.getAttribute('data-package'));
    assert.deepStrictEqual(shown, ['com.example.music'], 'what is sent is what the page shows selected');

    // The exit combo with no owner PIN: a note next to it; with one, or when the car can't say, none.
    const apps = [{ package: 'com.example.music', label: 'Music' }];
    assert.strictEqual((await loadPage(apps, preset, { ownerPin: false })).elements.get('smComboPinNote').hidden, false);
    assert.strictEqual((await loadPage(apps, preset, { ownerPin: true })).elements.get('smComboPinNote').hidden, true);
    assert.strictEqual((await loadPage(apps, preset, {})).elements.get('smComboPinNote').hidden, true);

    // A hidden visit on: the cluster row, the exit combo's PIN note, and the ADB rescue without the Downloads copy.
    const status = { success: true, enabled: true, active: true, restoring: false, hidden: true, entryHidden: true,
        home: { state: 'handed', stockHome: true }, cluster: 'stock', keep: { dashcam: true, alerts: true },
        hiddenPackages: [], disabledFeatures: [], lastError: '', serverLocalDate: '2026-12-16',
        endsAtEpochMs: 1797000000000, rescueScriptPath: '/data/local/tmp/overdrive-service-mode-rescue.sh' };
    const visit = (await loadPage(apps, preset, { ownerPin: false, status: status })).elements;
    const details = visit.get('smActiveDetails').textContent;
    assert.ok(details.indexOf('Cluster') >= 0 && details.indexOf('BYD\'s own') >= 0, details);
    assert.ok(details.indexOf('Set an owner PIN') >= 0, 'the PIN note by the visit\'s combo too: ' + details);
    const hint = visit.get('smRecoveryHint');
    assert.strictEqual(hint.hidden, false, 'a hidden visit shows the ADB rescue');
    const hintText = hint.textContent;
    assert.ok(hintText.indexOf('sh /data/local/tmp/overdrive-service-mode-rescue.sh') >= 0, hintText);
    assert.ok(hintText.indexOf('Downloads') < 0, 'no Downloads copy for a hidden visit: ' + hintText);
    status.cluster = 'overdrive';
    const closing = (await loadPage(apps, preset, { ownerPin: true, status: status })).elements;
    assert.ok(closing.get('smActiveDetails').textContent.indexOf('OverDrive\'s, still closing') >= 0);
    assert.ok(closing.get('smActiveDetails').textContent.indexOf('Set an owner PIN') < 0);

    console.log('service_mode_preset_apps_harness: OK');
})().catch(error => {
    console.error(error);
    process.exit(1);
});
