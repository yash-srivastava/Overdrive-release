'use strict';

// Run with: node app/src/test/js/events_select_all_matching_harness.js
// Per-page picker validates/persists, select-all-matching walks every filtered
// page (capped at 100 picks in Events mode), and bulk delete chunks at the
// server's 100-per-call cap with the full count in the confirm.
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const src = fs.readFileSync(path.resolve(__dirname, '../../main/assets/web/shared/events.js'), 'utf8');

function load(fetchImpl, store) {
    const seen = { toasts: [], confirms: [], urls: [] };
    const sandbox = {
        window: {}, document: { getElementById: () => null }, console,
        localStorage: {
            getItem: (k) => (k in store ? store[k] : null),
            setItem: (k, v) => { store[k] = v; }
        },
        fetch: async (url, opts) => { seen.urls.push(url); return fetchImpl(url, opts); }
    };
    sandbox.window.BYD = {
        i18n: {
            t: (k, vars) => k + (vars ? JSON.stringify(vars) : ''),
            plural: (k, n) => k + ':' + n
        },
        utils: { confirmDialog: async (o) => { seen.confirms.push(o); return true; } },
        core: { toast: (msg, kind) => seen.toasts.push([msg, kind]) }
    };
    sandbox.BYD = sandbox.window.BYD;
    vm.createContext(sandbox);
    vm.runInContext(src, sandbox, { filename: 'events.js' });
    const ev = sandbox.window.BYD.events;
    ev.renderRecordings = () => {};
    ev.loadRecordings = async () => {};
    return { ev, seen };
}

const recs = (from, n) => Array.from({ length: n }, (_, i) => ({ id: 'id' + (from + i), filename: 'f' + (from + i) + '.mp4' }));

(async () => {
    // Saved page size is honoured; junk falls back to 12.
    assert.strictEqual(load(async () => ({}), { 'byd.events.pageSize': '96' }).ev.pageSize, 96);
    assert.strictEqual(load(async () => ({}), { 'byd.events.pageSize': '999' }).ev.pageSize, 12);

    // setPageSize validates, persists, resets to page 1.
    {
        const store = {};
        const { ev } = load(async () => ({}), store);
        ev.currentPage = 7;
        ev.setPageSize('200');
        assert.strictEqual(ev.pageSize, 200);
        assert.strictEqual(ev.currentPage, 1);
        assert.strictEqual(store['byd.events.pageSize'], '200');
        ev.setPageSize('13');
        assert.strictEqual(ev.pageSize, 200, 'unlisted size refused');
    }

    // Select-all-matching walks all filtered pages at pageSize=200.
    {
        const pages = { 1: recs(0, 200), 2: recs(200, 50) };
        const { ev, seen } = load(async (url) => {
            const page = Number(/[?&]page=(\d+)/.exec(url)[1]);
            assert.ok(url.includes('pageSize=200'), url);
            assert.ok(url.includes('type=sentry'), 'current filter carried: ' + url);
            return { json: async () => ({ success: true, recordings: pages[page], totalPages: 2, totalCount: 250 }) };
        }, {});
        ev.currentFilter = 'sentry';
        await ev.selectAllMatching();
        assert.strictEqual(ev.selectedFiles.size, 250);
        assert.strictEqual(ev._selRows.size, 250);
        assert.strictEqual(seen.urls.length, 2);
    }

    // Events mode caps picks at 100 and says so.
    {
        const { ev, seen } = load(async () => ({
            json: async () => ({ success: true, recordings: recs(0, 200), totalPages: 3, totalCount: 450 })
        }), {});
        ev._group = { saved: 'event', dash: true, effective: true };
        await ev.selectAllMatching();
        assert.strictEqual(ev.selectedFiles.size, 100);
        assert.ok(seen.toasts.some(([m]) => m.startsWith('events.select_limit')), JSON.stringify(seen.toasts));
    }

    // Bulk delete of 250 cross-page picks: confirm names 250, calls chunk 100/100/50.
    {
        const sizes = [];
        const { ev, seen } = load(async (url, opts) => {
            assert.strictEqual(url, '/api/recordings/batch-delete');
            const body = JSON.parse(opts.body);
            sizes.push(body.ids.length + body.filenames.length);
            return { json: async () => ({ success: true, deleted: sizes[sizes.length - 1], failed: 0 }) };
        }, {});
        ev.recordings = [];
        for (const rec of recs(0, 250)) { ev.selectedFiles.add(rec.id); ev._selRows.set(rec.id, rec); }
        ev._confirmDelete = async (title) => { seen.confirms.push(title); return true; };
        ev.selectMode = true;
        ev.exitSelectMode = () => {};
        for (const fn of ['_invalidatePlaceMemo', 'loadDatesWithRecordings', 'loadStorageStats']) ev[fn] = async () => {};
        await ev.batchDelete();
        assert.deepStrictEqual(seen.confirms, ['events.confirm_delete_n:250']);
        assert.deepStrictEqual(sizes, [100, 100, 50]);
        assert.ok(seen.toasts.some(([m]) => m.includes('"deleted":250')), JSON.stringify(seen.toasts));
    }

    // A refused batch (a cancelled passkey) ends the delete: no further call, the server's text shown.
    {
        let calls = 0;
        const { ev, seen } = load(async () => {
            calls++;
            return { json: async () => ({ success: false, error: 'Cancelled' }) };
        }, {});
        ev.recordings = [];
        for (const rec of recs(0, 250)) { ev.selectedFiles.add(rec.id); ev._selRows.set(rec.id, rec); }
        ev._confirmDelete = async () => true;
        ev.selectMode = true;
        for (const fn of ['_invalidatePlaceMemo', 'loadDatesWithRecordings', 'loadStorageStats']) ev[fn] = async () => {};
        await ev.batchDelete();
        assert.strictEqual(calls, 1);
        assert.ok(seen.toasts.some(([m, k]) => k === 'error' && m.includes('Cancelled')), JSON.stringify(seen.toasts));
        assert.strictEqual(ev.selectedFiles.size, 250, 'nothing deleted: the picks stay');
    }

    // Deselect while the pages are still being read wins; a warming index is a failure, not "none".
    {
        let release;
        const { ev } = load(() => new Promise(r => { release = () => r({ json: async () =>
            ({ success: true, recordings: recs(0, 5), totalPages: 1, totalCount: 5 }) }); }), {});
        const run = ev.selectAllMatching();
        ev.deselectAll();
        release();
        await run;
        assert.strictEqual(ev.selectedFiles.size, 0);
        const warm = load(async () => ({ json: async () => ({ success: true, warming: true, recordings: [], totalPages: 1 }) }), {});
        await warm.ev.selectAllMatching();
        assert.ok(warm.seen.toasts.some(([m]) => m === 'events.select_all_matching_failed'));
    }

    const en = JSON.parse(fs.readFileSync(path.resolve(__dirname, '../../main/assets/web/i18n/en.json'), 'utf8')).events;
    for (const k of ['per_page', 'select_all_matching', 'select_all_matching_failed']) assert.ok(en[k], 'en.json has events.' + k);
    console.log('events_select_all_matching_harness: per-page, select-all-matching and chunked delete passed');
})().catch((e) => { console.error(e); process.exit(1); });
