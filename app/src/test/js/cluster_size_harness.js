// The cluster size nobody has picked is the one the car reports, and no page saves another unasked (#2813).
'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const shared = name => fs.readFileSync(path.join(__dirname, '../../main/assets/web/shared', name), 'utf8');
const settle = async () => { for (let i = 0; i < 30; i++) await new Promise(r => setImmediate(r)); };

/** A page with every element it asks for, a saved config and a daemon that uses [size] (undefined: an older one). */
function world(blindspot, size) {
    const els = {}, posts = [], gets = [];
    const element = () => ({ value: '', style: {}, dataset: {}, textContent: '', disabled: false, checked: false, listeners: {},
        classList: { add() {}, remove() {}, toggle() {}, contains: () => false }, setAttribute() {}, removeAttribute() {}, getAttribute: () => null,
        appendChild() {}, querySelector: () => null, querySelectorAll: () => [], closest: () => null,
        addEventListener(name, fn) { this.listeners[name] = fn; } });
    const get = id => els[id] || (els[id] = Object.assign(element(), { id }));
    const status = { success: true, projecting: false };
    if (size !== undefined) status.clusterSize = size;
    const BYD = { i18n: { t: k => k, hydrate() {}, onChange() {}, getLang: () => 'en' }, utils: { toast() {}, unlockSettingsHydration() {} },
        units: { mode: () => 'metric', num: String, secondSuffix: () => ' s' } };
    const document = { hidden: false, activeElement: null, documentElement: element(), getElementById: get, createElement: element,
        querySelector: () => null, querySelectorAll: () => [], addEventListener() {} };
    const context = { BYD, document, console: { log() {}, warn() {}, error() {} }, setTimeout: () => 0, clearTimeout() {}, setInterval: () => 0,
        clearInterval() {}, location: { hostname: 'localhost', search: '', hash: '' }, navigator: {}, localStorage: { getItem: () => null, setItem() {} },
        fetch: async (url, opts) => {
            if (opts && opts.method === 'POST') { posts.push(JSON.parse(opts.body)); return { ok: true, json: async () => ({ success: true }) }; }
            gets.push(url);
            const reply = url.includes('/api/settings/unified') ? { success: true, config: { blindspot, roadSense: {}, navMap: {}, surveillance: {} } }
                : url.includes('/api/navmap/cluster/status') ? (size === null ? { success: false } : status) : { success: true };
            return { ok: true, json: async () => JSON.parse(JSON.stringify(reply)) };
        } };
    context.window = context;
    context.addEventListener = () => {};
    vm.createContext(context);
    return { context, get, posts, gets };
}

async function roadSense(blindspot, size) {
    const w = world(blindspot, size);
    vm.runInContext(shared('road-sense.js'), w.context);
    const page = w.context.RoadSenseSettings;
    await page.init();
    await settle();
    return Object.assign(w, { page, shown: () => [w.get('rsClusterLayout').value, w.get('bsClusterLayout').value] });
}

async function picker(blindspot, size) {
    const w = world(blindspot, size);
    vm.runInContext(shared('cluster-projection.js'), w.context);
    w.context.ClusterProjection.renderInto('host', 'size');
    await settle();
    return Object.assign(w, { select: w.get('size') });
}

const tests = {
    async 'nothing saved: both pickers show what the car reports'() {
        for (const size of [29, 30, 31]) assert.deepEqual((await roadSense({}, size)).shown(), [String(size), String(size)]);
    },
    async 'placing the blind-spot card saves no size that nobody picked'() {
        const w = await roadSense({}, 30);
        w.page.bsSetTarget('cluster');
        w.page.bsSetSize(60);
        assert.equal(w.get('bsApplyBtn').disabled, false);
        await w.page.bsApplyDisplay();
        assert.equal(w.posts.length, 1);
        assert.equal(w.posts[0].data.target, 'cluster');
        assert.equal(w.posts[0].data.geometryCluster.sizePct, 60);
        assert.ok(!('clusterSizeProfile' in w.posts[0].data));
    },
    async 'a size that is picked is saved, with Apply on one tab and at once on the other'() {
        let w = await roadSense({}, 30);
        assert.equal(w.get('bsApplyBtn').disabled, true);
        w.page.bsSetClusterLayout('29');
        await w.page.bsApplyDisplay();
        assert.equal(w.posts[0].data.clusterSizeProfile, 29);
        w = await roadSense({}, 30);
        await w.page.mapSetClusterLayout('31');
        assert.deepEqual(w.posts[0].data, { clusterSizeProfile: 31 });
    },
    async 'a saved size stays, and is not saved again with the card'() {
        const w = await roadSense({ clusterSizeProfile: 29 }, 29);
        assert.deepEqual(w.shown(), ['29', '29']);
        w.page.bsSetSize(55);
        await w.page.bsApplyDisplay();
        assert.ok(!('clusterSizeProfile' in w.posts[0].data));
    },
    async 'a size picked but not applied yet survives the next status'() {
        const w = await roadSense({}, 30);
        w.page.bsSetClusterLayout('29');
        await w.page.loadClusterStatus();
        assert.equal(w.page.config.bsClusterLayout, 29);
        await w.page.bsApplyDisplay();
        assert.equal(w.posts[0].data.clusterSizeProfile, 29);
    },
    async 'an older daemon says nothing: 10.25" shows as before, and is not saved'() {
        const w = await roadSense({}, undefined);
        assert.deepEqual(w.shown(), ['31', '31']);
        w.page.bsSetSize(55);
        await w.page.bsApplyDisplay();
        assert.ok(!('clusterSizeProfile' in w.posts[0].data));
    },
    async 'the picker of the other pages: the car\'s size, a saved one, and 10.25" when nothing is known'() {
        assert.equal((await picker({}, 30)).select.value, '30');
        assert.equal((await picker({}, 29)).select.value, '29');
        const saved = await picker({ clusterSizeProfile: 31 }, 31);
        assert.equal(saved.select.value, '31');
        assert.ok(!saved.gets.some(u => u.includes('cluster/status')), 'a saved size needs no second question');
        assert.equal((await picker({}, undefined)).select.value, '31');
        assert.equal((await picker({}, null)).select.value, '31');
    },
    async 'a pick on the other pages is saved'() {
        const w = await picker({}, 30);
        w.select.value = '29';
        w.select.listeners.change();
        await settle();
        assert.deepEqual(w.posts[0].data, { clusterSizeProfile: 29 });
    }
};

(async () => {
    for (const [name, test] of Object.entries(tests)) {
        try { await test(); } catch (e) { console.error('FAILED: ' + name); throw e; }
        console.log('ok  ' + name);
    }
})().catch(e => { console.error(e.message); process.exit(1); });
