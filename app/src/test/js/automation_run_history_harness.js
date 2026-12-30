'use strict';
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

// Run history UI: the list keeps run summaries apart from the automation objects, the card's
// Last run box and the History dialog render daemon text as text, and every key exists.
const root = path.resolve(__dirname, '../../main/assets/web');
const source = fs.readFileSync(path.join(root, 'shared/automations.js'), 'utf8');
const en = JSON.parse(fs.readFileSync(path.join(root, 'i18n/en.json'), 'utf8'));

// The head-unit WebView is Chrome 58-74: no optional chaining or nullish coalescing in code.
const code = source.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|\s)\/\/.*$/gm, '$1');
assert(!/\?\.[A-Za-z_$(\[]/.test(code), 'optional chaining in automations.js');
assert(!/\?\?/.test(code), 'nullish coalescing in automations.js');

const innerHtmlWrites = [];
function element(tag) {
    const classes = new Set();
    const listeners = {};
    const node = {
        tagName: String(tag).toUpperCase(), children: [], parent: null, attributes: {}, style: {},
        id: '', type: '', title: '', value: '', disabled: false, _text: '',
        classList: {
            add: (...names) => names.forEach(n => classes.add(n)),
            remove: (...names) => names.forEach(n => classes.delete(n)),
            contains: n => classes.has(n),
            toggle: (n, on) => ((on === undefined ? !classes.has(n) : on) ? classes.add(n) : classes.delete(n))
        },
        get className() { return Array.from(classes).join(' '); },
        set className(v) { classes.clear(); String(v).split(/\s+/).filter(Boolean).forEach(n => classes.add(n)); },
        get textContent() { return node._text + node.children.map(c => c.textContent).join(''); },
        set textContent(v) { node.children = []; node._text = v == null ? '' : String(v); },
        get innerHTML() { return node._text; },
        set innerHTML(v) { innerHtmlWrites.push(node); node.children = []; node._text = String(v); },
        append(...items) {
            for (const item of items) {
                if (typeof item === 'string') { node._text += item; continue; }
                item.parent = node;
                node.children.push(item);
            }
        },
        appendChild(item) { node.append(item); return item; },
        remove() {
            if (!node.parent) return;
            node.parent.children.splice(node.parent.children.indexOf(node), 1);
            node.parent = null;
        },
        setAttribute(k, v) { node.attributes[k] = String(v); },
        getAttribute(k) { return k in node.attributes ? node.attributes[k] : null; },
        addEventListener(type, fn) { (listeners[type] = listeners[type] || []).push(fn); },
        removeEventListener(type, fn) { listeners[type] = (listeners[type] || []).filter(f => f !== fn); },
        fire(type, ev) { (listeners[type] || []).slice().forEach(fn => fn(ev || { target: node })); },
        focus() {},
        closest() { return null; }
    };
    return node;
}
function all(node, cls, out) {
    out = out || [];
    if (node.classList.contains(cls)) out.push(node);
    node.children.forEach(c => all(c, cls, out));
    return out;
}
function within(node, ancestor) {
    for (let n = node; n; n = n.parent) if (n === ancestor) return true;
    return false;
}

const missing = new Set();
function lookup(key) {
    let cur = en;
    for (const part of key.split('.')) {
        if (cur == null) return null;
        cur = cur[part];
    }
    return cur == null ? null : cur;
}
const fill = (s, vars) => (vars ? String(s).replace(/\{(\w+)\}/g, (m, n) => (vars[n] != null ? vars[n] : m)) : s);
const i18n = {
    t(key, vars) {
        let v = lookup(key);
        if (v == null) { missing.add(key); return key; }
        if (typeof v === 'object') v = v.other;
        return fill(v, vars);
    },
    plural(key, n, vars) {
        const v = lookup(key);
        if (v == null) { missing.add(key); return key; }
        if (typeof v === 'string') return fill(v, vars);
        return fill(n === 1 ? v.one : v.other, vars);
    }
};

const docListeners = {};
const byId = { automationList: element('div'), emptyState: element('div') };
const body = element('body');
const document = {
    body,
    documentElement: { lang: 'en' },
    hidden: false,
    createElement: element,
    getElementById: id => byId[id] || null,
    querySelectorAll: () => [],
    addEventListener(type, fn) { (docListeners[type] = docListeners[type] || []).push(fn); },
    removeEventListener(type, fn) { docListeners[type] = (docListeners[type] || []).filter(f => f !== fn); }
};
const responses = {};
const fetch = (url) => {
    const key = Object.keys(responses).find(k => url.indexOf(k) === 0);
    if (!key) return Promise.reject(new Error('unexpected fetch ' + url));
    return Promise.resolve({ ok: true, json: () => Promise.resolve(JSON.parse(JSON.stringify(responses[key]))) });
};
const BYD = { i18n };
const sandbox = {
    BYD, window: { BYD }, document, fetch, console, setTimeout: () => 0, clearTimeout() {},
    localStorage: { getItem: () => null, setItem() {} }, Intl, Date, JSON, Math, Object, Array, String,
    Promise, Set, Error
};
vm.runInNewContext(source, sandbox);
const page = BYD.automations;
page.schema = [
    { id: 'triggers', label: 'When', options: [{ id: 'gear', label: 'Gear' }] },
    { id: 'actions', label: 'Then', options: [
        { id: 'unlock', label: 'Unlock Vehicle' }, { id: 'notification', label: 'Notification' },
        { id: 'if', label: 'If' }, { id: 'lock', label: 'Lock Vehicle' }] }
];

const now = Date.now();
const evil = '<img src=x onerror=alert(1)>';
const failedRun = {
    at: now - 120000, status: 'failed', source: 'test', run: true, durationMs: 1840,
    failedAction: 'unlock', reason: 'vehicle_unreachable', message: 'Couldn\'t reach the car ' + evil
};

(async () => {
    responses['/api/automations/list'] = {
        a1: { name: 'Morning', triggers: [], actions: [], lastRun: failedRun,
            lastCheck: { at: now - 60000, lastAt: now - 30000, count: 3, status: 'conditions_not_met',
                source: 'trigger', trigger: 'gear' } },
        a2: { name: 'Plain', triggers: [], actions: [] }
    };
    await page.loadAutomations();

    // Summaries leave the automation objects (Copy / Edit / Save and community shares use them).
    assert.strictEqual(page.automations.a1.lastRun, undefined);
    assert.strictEqual(page.automations.a1.lastCheck, undefined);
    assert.strictEqual(page.runSummaries.a1.lastRun.status, 'failed');
    assert.strictEqual(page.runSummaries.a2, undefined);

    const cards = byId.automationList.children;
    assert.strictEqual(cards.length, 2);
    const box = all(cards[0], 'automation-last-run')[0];
    assert(box, 'the failed automation shows a Last run box');
    assert(box.classList.contains('is-error'));
    assert.strictEqual(all(cards[1], 'automation-last-run').length, 0, 'no box without history');
    assert(all(box, 'run-badge-error').length === 1);
    assert.strictEqual(all(box, 'run-badge')[0].textContent, 'Failed');
    assert.strictEqual(all(box, 'run-entry-source')[0].textContent, 'Run now (conditions skipped)');
    const reason = all(box, 'run-entry-reason')[0].textContent;
    assert.strictEqual(reason, 'Action failed: Unlock Vehicle. Couldn\'t reach the car ' + evil);
    assert(/^Since then: Conditions not met · Trigger: Gear · 3 times · /.test(all(box, 'last-run-since')[0].textContent));
    assert(/ · 2 min ago$/.test(all(box, 'run-time')[0].textContent));
    assert.strictEqual(all(box, 'run-duration')[0].textContent, '1.8 s');

    // History dialog: steps, nested failure, Escape closes it.
    responses['/api/automations/history/a1'] = { success: true, id: 'a1', entries: [
        failedRun,
        { at: now - 3600000, status: 'aborted', source: 'trigger', trigger: 'gear', run: true, branch: 'else',
            durationMs: 30200, failedAction: 'if', reason: 'timed_out',
            steps: [{ type: 'if', status: 'aborted', reason: 'timed_out' }, { type: 'notification', status: 'skipped' }] },
        { at: now - 7200000, status: 'failed', source: 'steering_key', trigger: 'steeringKey', run: true, durationMs: 40,
            failedAction: 'lock', reason: 'not_supported', moreSteps: 2,
            steps: [{ type: 'if', status: 'failed', failedAction: 'lock', reason: 'not_supported' },
                { type: 'notification', status: 'ok' }] }
    ] };
    all(box, 'last-run-history')[0].fire('click');
    await new Promise(resolve => setImmediate(resolve));
    await new Promise(resolve => setImmediate(resolve));
    assert.strictEqual(body.children.length, 1);
    const dialog = body.children[0];
    const entries = all(dialog, 'run-entry');
    assert.strictEqual(entries.length, 3);
    assert.strictEqual(all(entries[1], 'run-entry-reason')[0].textContent,
        'Stopped at: If. The wait timed out, so the remaining actions were skipped.');
    assert(all(entries[1], 'run-entry-source')[0].textContent.indexOf('Else branch') > 0);
    const steps = all(entries[2], 'run-step');
    assert.strictEqual(steps.length, 3);
    assert.strictEqual(all(steps[0], 'run-step-reason')[0].textContent,
        'Lock Vehicle: This control isn\'t available on this car right now.');
    assert.strictEqual(all(steps[1], 'run-step-status')[0].textContent, 'Done');
    assert.strictEqual(steps[2].textContent, '+2 more steps');
    assert.strictEqual(all(entries[2], 'run-entry-source')[0].textContent, 'Steering wheel key');
    (docListeners.keydown || []).slice().forEach(fn => fn({ key: 'Escape' }));
    assert.strictEqual(body.children.length, 0, 'Escape closes the dialog');

    // Unknown codes fall back to the generic reason; a failed history load says so.
    assert.strictEqual(page.runReasonText({ reason: 'something_new' }), 'The action did not succeed.');
    assert.strictEqual(page.runReasonText({ reason: 'unconfirmed' }), 'The car did not confirm the action.');
    delete responses['/api/automations/history/a1'];
    await page.showRunHistory('a1', { name: 'Morning' });
    assert.strictEqual(all(body.children[0], 'automation-history-list')[0].textContent,
        'Couldn\'t load the run history.');
    body.children[0].remove();

    // Daemon text never went through innerHTML, and every key the UI asked for exists.
    for (const node of innerHtmlWrites) {
        assert(!within(node, box), 'innerHTML inside the Last run box');
    }
    const runKeys = Array.from(missing).filter(k => k.indexOf('automation.run_') === 0
        && k !== 'automation.run_reason_something_new');
    assert.deepStrictEqual(runKeys, []);
    const used = source.match(/'automation\.run_[a-z_]+'/g).map(k => k.slice(1, -1))
        .filter(k => !/_$/.test(k));
    for (const key of used) assert(lookup(key) != null, 'missing en.json key ' + key);
    console.log('automation run history harness: ok');
})().catch(err => { console.error(err); process.exit(1); });
