'use strict';

// Run with: node app/src/test/js/muse_page_harness.js
// shared/muse.js: link host and setup text, relative times, outcome chips, the activity filter, the QR
// encoder (decoded back here, independently) and the page flow against a stubbed car. Tokens are made
// at run time; none may reach a log, a URL or the page after Done / page hide.
const assert = require('assert');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const web = path.resolve(__dirname, '../../main/assets/web');
const museSource = fs.readFileSync(path.join(web, 'shared/muse.js'), 'utf8');
const core = fs.readFileSync(path.join(web, 'shared/core.js'), 'utf8');
const end = core.indexOf('BYD.units =');
assert.ok(end > 0, 'i18n module boundary');
const i18nSource = core.slice(0, end);
const pageHtml = fs.readFileSync(path.join(web, 'local/muse.html'), 'utf8');
const en = JSON.parse(fs.readFileSync(path.join(web, 'i18n/en.json'), 'utf8'));
const GUIDE = 'https://overdrive-5lc.pages.dev/guide/muse/';

function newToken() { return 'odm_' + crypto.randomBytes(32).toString('base64url'); }
function flush() { return new Promise(resolve => setImmediate(resolve)); }
async function settle() { for (let i = 0; i < 12; i++) await flush(); }
function lookup(key) { return key.split('.').reduce((o, k) => (o == null ? undefined : o[k]), en); }

// ---- A small DOM: the elements muse.html names by id, plus created ones. ----
function fakeDocument(html) {
    const byId = new Map(), named = [], made = [];
    const doc = { hidden: false, activeElement: null, listeners: {} };
    class El {
        constructor(tag) {
            this.tagName = String(tag).toUpperCase();
            this.id = '';
            this.children = [];
            this.parentNode = null;
            this.attrs = {};
            this.listeners = {};
            this.style = {};
            this.hidden = false;
            this.disabled = false;
            this.checked = false;
            this.value = '';
            this.title = '';
            this.href = '';
            this.type = '';
            this.className = '';
            this._text = '';
            made.push(this);
        }
        get classList() {
            const self = this;
            const list = () => self.className.split(/\s+/).filter(Boolean);
            return {
                contains: c => list().indexOf(c) >= 0,
                add: c => { if (list().indexOf(c) < 0) self.className = list().concat([c]).join(' '); },
                remove: c => { self.className = list().filter(x => x !== c).join(' '); },
                toggle(c, force) {
                    const on = force === undefined ? !this.contains(c) : !!force;
                    if (on) this.add(c); else this.remove(c);
                    return on;
                }
            };
        }
        get firstChild() { return this.children[0] || null; }
        get textContent() { return this._text + this.children.map(c => c.textContent).join(''); }
        set textContent(v) { this._text = String(v); this.children.forEach(c => { c.parentNode = null; }); this.children = []; }
        appendChild(c) { c.parentNode = this; this.children.push(c); return c; }
        removeChild(c) {
            const i = this.children.indexOf(c);
            assert.ok(i >= 0, 'removeChild of a non-child');
            this.children.splice(i, 1);
            c.parentNode = null;
            return c;
        }
        setAttribute(k, v) { this.attrs[k] = String(v); }
        getAttribute(k) { return Object.prototype.hasOwnProperty.call(this.attrs, k) ? this.attrs[k] : null; }
        addEventListener(type, fn) { (this.listeners[type] = this.listeners[type] || []).push(fn); }
        fire(type, ev) { (this.listeners[type] || []).forEach(fn => fn.call(this, ev || { preventDefault() {} })); }
        focus() { doc.activeElement = this; }
        scrollIntoView() { doc.scrolledTo = this; }
        select() {}
    }
    const attached = e => {
        for (let n = e; n; n = n.parentNode) if (n === doc.body || byId.get(n.id) === n) return true;
        return false;
    };
    const flag = (attrs, name) => new RegExp('(^|\\s)' + name + '(?=[\\s>/]|$)').test(attrs);
    const tagRe = /<([a-zA-Z][a-zA-Z0-9]*)\b([^>]*)>/g;
    let m;
    while ((m = tagRe.exec(html))) {
        const attrs = m[2];
        const id = /\sid="([^"]+)"/.exec(attrs), name = /\sname="([^"]+)"/.exec(attrs);
        if (!id && !name) continue;
        const e = new El(m[1]);
        e.hidden = flag(attrs, 'hidden');
        e.checked = flag(attrs, 'checked');
        e.disabled = flag(attrs, 'disabled');
        const value = /\svalue="([^"]*)"/.exec(attrs);
        if (value) e.value = value[1];
        if (id) {
            assert.ok(!byId.has(id[1]), 'duplicate id ' + id[1]);
            e.id = id[1];
            byId.set(id[1], e);
        }
        if (name) {
            e.name = name[1];
            named.push(e);
        }
    }
    const selected = /<select[^>]*id="museExpiry"[\s\S]*?<option value="(\d+)" selected/.exec(html);
    assert.ok(selected, 'expiry has a default');
    byId.get('museExpiry').value = selected[1];
    Object.assign(doc, {
        El, byId, made,
        body: new El('body'),
        documentElement: { setAttribute() {}, getAttribute() { return null; } },
        // Page elements, then attached ones the script made (a detached row no longer counts).
        getElementById: id => byId.get(id) || made.find(e => e.id === id && attached(e)) || null,
        getElementsByName: n => named.filter(e => e.name === n),
        createElement: tag => new El(tag),
        createElementNS: (ns, tag) => new El(tag),
        querySelectorAll: () => [],
        addEventListener(type, fn) { (doc.listeners[type] = doc.listeners[type] || []).push(fn); },
        execCommand: () => false
    });
    return doc;
}

const TOOLS = [
    ['get_vehicle_status', 'Vehicle status', 'read'], ['get_location', 'Location', 'read'],
    ['get_sentry_status', 'Sentry status', 'read'], ['list_sentry_events', 'Sentry events', 'read'],
    ['get_event_snapshot', 'Event snapshot', 'read'], ['get_camera_snapshot', 'Camera snapshot', 'read'],
    ['get_recording_status', 'Recording status', 'read'], ['get_automations', 'Automations', 'read'],
    ['get_health', 'Health', 'read'], ['get_notifications', 'Notifications', 'read'],
    ['list_trips', 'Trips', 'read'], ['list_saved_places', 'Saved places', 'read'],
    ['set_climate', 'Climate', 'control'], ['set_charge_limit', 'Charge limit', 'control'],
    ['set_seat_heating', 'Seat heating', 'control'], ['set_seat_ventilation', 'Seat ventilation', 'control'],
    ['set_steering_wheel_heating', 'Steering wheel heating', 'control'], ['set_sentry', 'Sentry', 'control'],
    ['run_automation', 'Run automation', 'control'], ['lock_car', 'Lock', 'control'],
    ['set_destination', 'Destination', 'control'], ['cancel_destination', 'Cancel destination', 'control']
].map(([name, title, scope]) => ({ name, title, scope, description: 'Model-facing text.' }));

// The page in a VM with core's real i18n, a stubbed car and a captured console.
async function environment(opts) {
    opts = opts || {};
    const doc = fakeDocument(pageHtml);
    const logs = [], toasts = [], clipboard = [], requests = [], timers = [], winListeners = {};
    const record = level => function () { logs.push(level + ' ' + Array.prototype.join.call(arguments, ' ')); };
    const now = Math.floor(Date.now() / 1000);
    const car = {
        enabled: !!opts.enabled, allowControl: !!opts.allowControl, lockOn: !!opts.lockOn, tokens: [], made: [],
        endpoint: opts.endpoint !== undefined ? opts.endpoint
            : { url: 'https://car.example.com/mcp', kind: 'cloudflared', stable: true, note: '' },
        links: opts.links || [],
        audit: [
            { t: now - 30, id: 'a1', label: 'Phone', m: 'tools/call', tool: 'set_climate', ok: true, code: '', ms: 420, link: 'cloudflared', s: 'Climate on, 21 °C' },
            { t: (now - 7200) * 1000, id: 'a1', label: 'Phone', m: 'tools/call', tool: 'get_vehicle_status', ok: true, code: '', ms: 80, link: 'cloudflared', s: 'Battery 81 %' },
            { t: now - 90000, id: 'b2', label: 'Laptop', m: 'tools/call', tool: 'lock_car', ok: false, code: 'control_disabled', ms: 5, link: 'zrok', s: '' },
            { t: now - 100000, id: 'b2', label: 'Laptop', m: 'initialize', ok: true, code: '', ms: 3, link: 'zrok', s: '' },
            { t: now - 100500, id: '', label: '', m: 'http', tool: '', ok: false, code: 'invalid_token', ms: 1, link: 'zrok', s: '' },
            // The client names itself in initialize: markup and a direction override must stay inert text.
            { t: now - 100600, id: 'c3', label: 'Evil\nname', m: 'initialize', ok: true, code: '', ms: 2, link: 'nowhere',
                s: '<img src=x onerror=alert(1)>' + String.fromCharCode(0x202e) + 'gro.live' },
            { t: now - 100700, id: 'd4', label: null, m: 'tools/call', tool: 'get_location', ok: true, code: null, ms: 9, link: 'local', s: null }
        ],
        next: {}
    };
    car.status = () => ({
        success: true, enabled: car.enabled, allowControl: car.allowControl, lockOn: car.lockOn,
        endpoint: car.endpoint, links: car.links, tokens: car.tokens.slice(), maxTokens: 10,
        limits: { readPerMin: 60, controlPerMin: 12, cameraPerMin: 6 }, guideUrl: GUIDE
    });
    const routes = {
        'GET /api/mcp/status': () => [200, car.status()],
        'GET /api/mcp/tools': () => [200, { success: true, tools: TOOLS }],
        'GET /api/mcp/audit?limit=200': () => [200, { success: true, entries: car.audit }],
        'POST /api/mcp/settings': body => {
            if (typeof body.enabled === 'boolean') car.enabled = body.enabled;
            if (typeof body.allowControl === 'boolean') car.allowControl = body.allowControl;
            return [200, car.status()];
        },
        'POST /api/mcp/tokens': body => {
            const token = newToken();
            const info = {
                id: crypto.randomBytes(6).toString('hex'), label: body.label, scope: body.scope,
                createdSec: now, expiresSec: body.expiresInDays ? now + body.expiresInDays * 86400 : 0,
                lastUsedSec: 0, lastUsedLink: ''
            };
            car.tokens.push(info);
            car.made.push(token);
            return [200, { success: true, token, info, endpoint: car.endpoint }];
        },
        'POST /api/mcp/tokens/revoke': body => {
            car.tokens = car.tokens.filter(x => x.id !== body.id);
            return [200, { success: true }];
        },
        'POST /api/mcp/tokens/scope': body => {
            const tok = car.tokens.find(x => x.id === body.id);
            if (!tok) return [404, { success: false, error: 'That token isn\'t there anymore.' }];
            if (body.scope !== 'read' && body.scope !== 'control') return [400, { success: false, error: 'Bad scope.' }];
            tok.scope = body.scope;
            return [200, { success: true, info: Object.assign({}, tok) }];
        },
        'POST /api/mcp/tokens/revoke-all': () => {
            const revoked = car.tokens.length;
            car.tokens = [];
            return [200, { success: true, revoked }];
        },
        'POST /api/mcp/audit/clear': () => {
            car.audit = [];
            return [200, { success: true }];
        }
    };
    const ctx = {
        console: { log: record('log'), info: record('info'), warn: record('warn'), error: record('error'), debug: record('debug') },
        document: doc,
        navigator: {
            language: 'en',
            clipboard: { writeText: text => { clipboard.push(text); return Promise.resolve(); } }
        },
        fetch: url => {
            assert.ok(String(url).indexOf('/i18n/') === 0, 'only catalogs go through plain fetch: ' + url);
            return Promise.resolve({ ok: true, json: () => Promise.resolve(JSON.parse(JSON.stringify(en))) });
        },
        BYDAuth: {
            fetch(url, options) {
                const method = (options && options.method) || 'GET';
                const body = options && options.body ? JSON.parse(options.body) : {};
                requests.push({ method, url, body, raw: options && options.body });
                const key = method + ' ' + url;
                const handler = car.next[key] || routes[key];
                delete car.next[key];
                assert.ok(handler, 'unexpected request ' + key);
                // A route may answer later (a Promise), to hold a request open.
                // Replies are copies, as off the wire: the page never shares the car's objects.
                return Promise.resolve(handler(body)).then(([status, json]) =>
                    ({ ok: status < 400, status, json: () => Promise.resolve(JSON.parse(JSON.stringify(json))) }));
            }
        },
        setInterval: (fn, ms) => { timers.push([fn, ms]); return timers.length; },
        clearInterval() {},
        setTimeout: fn => { fn(); return 0; },
        addEventListener: (type, fn) => { (winListeners[type] = winListeners[type] || []).push(fn); }
    };
    ctx.window = ctx;
    ctx.BYD = { utils: {
        toast: (message, kind) => toasts.push([kind, message]),
        confirmDialog: () => Promise.resolve(opts.confirm !== false)
    } };
    vm.runInNewContext(i18nSource, ctx, { filename: 'core-i18n.js' });
    vm.runInNewContext(museSource, ctx, { filename: 'muse.js' });
    await ctx.BYD.i18n.setLang('en', { persist: false });
    const $ = id => {
        const e = doc.getElementById(id);
        assert.ok(e, 'missing #' + id);
        return e;
    };
    // Everything the page still holds: text, values, titles and attributes of every element.
    const pageText = () => doc.made.map(e => [e.textContent, e.value, e.title, e.href]
        .concat(Object.keys(e.attrs).map(k => e.attrs[k])).join('\n')).join('\n');
    return { ctx, doc, $, car, logs, toasts, clipboard, requests, timers, winListeners, now, pageText, muse: ctx.BYD.muse };
}

// ---- Independent QR decoder: layout, format and version BCH, RS syndromes, then the payload. ----
const EXP = new Array(512), LOG = new Array(256);
for (let i = 0, x = 1; i < 255; i++) {
    EXP[i] = x;
    LOG[x] = i;
    x <<= 1;
    if (x & 0x100) x ^= 0x11D;
}
for (let i = 255; i < 512; i++) EXP[i] = EXP[i - 255];
const gmul = (a, b) => (a && b ? EXP[LOG[a] + LOG[b]] : 0);
const TOTAL = { 1: 26, 2: 44, 3: 70, 4: 100, 5: 134, 6: 172, 7: 196, 8: 242, 9: 292, 10: 346 };
const ALIGN = { 1: [], 2: [6, 18], 3: [6, 22], 4: [6, 26], 5: [6, 30], 6: [6, 34], 7: [6, 22, 38], 8: [6, 24, 42], 9: [6, 26, 46], 10: [6, 28, 50] };
const EC = { // [EC codewords per block, blocks], versions 1-10
    L: [[7, 1], [10, 1], [15, 1], [20, 1], [26, 1], [18, 2], [20, 2], [24, 2], [30, 2], [18, 4]],
    M: [[10, 1], [16, 1], [26, 1], [18, 2], [24, 2], [16, 4], [18, 4], [22, 4], [22, 5], [26, 5]],
    Q: [[13, 1], [22, 1], [18, 2], [26, 2], [18, 4], [24, 4], [18, 6], [22, 6], [20, 8], [24, 8]],
    H: [[17, 1], [28, 1], [22, 2], [16, 4], [22, 4], [28, 4], [26, 5], [26, 6], [24, 8], [28, 8]]
};
const LEVEL_BITS = { 1: 'L', 0: 'M', 3: 'Q', 2: 'H' };
const MASKS = [
    (x, y) => (x + y) % 2 === 0, (x, y) => y % 2 === 0, (x, y) => x % 3 === 0, (x, y) => (x + y) % 3 === 0,
    (x, y) => (Math.floor(y / 2) + Math.floor(x / 3)) % 2 === 0, (x, y) => (x * y) % 2 + (x * y) % 3 === 0,
    (x, y) => ((x * y) % 2 + (x * y) % 3) % 2 === 0, (x, y) => ((x + y) % 2 + (x * y) % 3) % 2 === 0
];
function bchFormat(data) {
    let v = data << 10;
    for (let i = 14; i >= 10; i--) if (v & (1 << i)) v ^= 0x537 << (i - 10);
    return ((data << 10) | v) ^ 0x5412;
}
function bchVersion(ver) {
    let v = ver << 12;
    for (let i = 17; i >= 12; i--) if (v & (1 << i)) v ^= 0x1F25 << (i - 12);
    return (ver << 12) | v;
}

function decodeQr(qr) {
    const n = qr.size, ver = (n - 17) / 4;
    assert.ok(Number.isInteger(ver) && ver >= 1 && ver <= 10, 'size ' + n);
    assert.strictEqual(qr.modules.length, n);
    qr.modules.forEach(row => assert.strictEqual(row.length, n));
    const dark = (x, y) => qr.modules[y][x] === true;
    const fn = Array.from({ length: n }, () => new Array(n).fill(false));
    const mark = (x, y) => { if (x >= 0 && y >= 0 && x < n && y < n) fn[y][x] = true; };
    for (const [cx, cy] of [[3, 3], [n - 4, 3], [3, n - 4]]) {
        for (let dy = -4; dy <= 4; dy++) {
            for (let dx = -4; dx <= 4; dx++) {
                const x = cx + dx, y = cy + dy;
                if (x < 0 || y < 0 || x >= n || y >= n) continue;
                const d = Math.max(Math.abs(dx), Math.abs(dy));
                assert.strictEqual(dark(x, y), d !== 2 && d !== 4, 'finder module ' + x + ',' + y);
                mark(x, y);
            }
        }
    }
    for (let i = 0; i < n; i++) {
        if (i > 7 && i < n - 8) {
            assert.strictEqual(dark(i, 6), i % 2 === 0, 'timing row');
            assert.strictEqual(dark(6, i), i % 2 === 0, 'timing column');
        }
        mark(6, i);
        mark(i, 6);
    }
    const al = ALIGN[ver], last = al[al.length - 1];
    for (const ax of al) {
        for (const ay of al) {
            if ((ax === 6 && ay === 6) || (ax === 6 && ay === last) || (ax === last && ay === 6)) continue;
            for (let dy = -2; dy <= 2; dy++) {
                for (let dx = -2; dx <= 2; dx++) {
                    assert.strictEqual(dark(ax + dx, ay + dy), Math.max(Math.abs(dx), Math.abs(dy)) !== 1, 'alignment');
                    mark(ax + dx, ay + dy);
                }
            }
        }
    }
    assert.strictEqual(dark(8, n - 8), true, 'dark module');
    let f1 = 0, f2 = 0;
    const bit = (x, y) => (dark(x, y) ? 1 : 0);
    for (let i = 0; i <= 5; i++) f1 |= bit(8, i) << i;
    f1 |= bit(8, 7) << 6;
    f1 |= bit(8, 8) << 7;
    f1 |= bit(7, 8) << 8;
    for (let i = 9; i < 15; i++) f1 |= bit(14 - i, 8) << i;
    for (let i = 0; i < 8; i++) f2 |= bit(n - 1 - i, 8) << i;
    for (let i = 8; i < 15; i++) f2 |= bit(8, n - 15 + i) << i;
    assert.strictEqual(f1, f2, 'both format copies agree');
    let level = null, mask = -1;
    for (let lb = 0; lb < 4; lb++) {
        for (let mk = 0; mk < 8; mk++) {
            if (bchFormat(lb << 3 | mk) === f1) {
                level = LEVEL_BITS[lb];
                mask = mk;
            }
        }
    }
    assert.ok(level, 'format bits are a valid BCH word');
    for (let i = 0; i < 9; i++) {
        mark(8, i);
        mark(i, 8);
    }
    for (let i = 0; i < 8; i++) {
        mark(n - 1 - i, 8);
        mark(8, n - 1 - i);
    }
    if (ver >= 7) {
        let v1 = 0, v2 = 0;
        for (let i = 0; i < 18; i++) {
            const a = n - 11 + i % 3, b = Math.floor(i / 3);
            v1 |= bit(a, b) << i;
            v2 |= bit(b, a) << i;
            mark(a, b);
            mark(b, a);
        }
        assert.strictEqual(v1, bchVersion(ver), 'version bits');
        assert.strictEqual(v2, bchVersion(ver), 'version bits (second copy)');
    }
    const bits = [];
    let up = true;
    for (let right = n - 1; right >= 1; right -= 2) {
        if (right === 6) right = 5;
        for (let i = 0; i < n; i++) {
            const y = up ? n - 1 - i : i;
            for (const x of [right, right - 1]) {
                if (!fn[y][x]) bits.push(dark(x, y) !== MASKS[mask](x, y) ? 1 : 0);
            }
        }
        up = !up;
    }
    const total = TOTAL[ver];
    assert.ok(bits.length >= total * 8 && bits.length - total * 8 < 8, 'data module count');
    const cw = [];
    for (let i = 0; i < total; i++) {
        let b = 0;
        for (let k = 0; k < 8; k++) b = (b << 1) | bits[i * 8 + k];
        cw.push(b);
    }
    const [ecLen, nb] = EC[level][ver - 1];
    const shortBlocks = nb - total % nb, shortData = Math.floor(total / nb) - ecLen;
    const lens = Array.from({ length: nb }, (_, j) => shortData + (j >= shortBlocks ? 1 : 0));
    const dataBlocks = lens.map(() => []), ecBlocks = lens.map(() => []);
    let k = 0;
    for (let i = 0; i <= shortData; i++) for (let j = 0; j < nb; j++) if (i < lens[j]) dataBlocks[j].push(cw[k++]);
    for (let i = 0; i < ecLen; i++) for (let j = 0; j < nb; j++) ecBlocks[j].push(cw[k++]);
    assert.strictEqual(k, total);
    for (let j = 0; j < nb; j++) {
        const poly = dataBlocks[j].concat(ecBlocks[j]);
        for (let r = 0; r < ecLen; r++) {
            let s = 0;
            for (const c of poly) s = gmul(s, EXP[r]) ^ c;
            assert.strictEqual(s, 0, 'RS syndrome ' + r + ' of block ' + j);
        }
    }
    const data = [].concat(...dataBlocks);
    const stream = [];
    data.forEach(b => { for (let i = 7; i >= 0; i--) stream.push((b >> i) & 1); });
    let p = 0;
    const read = len => { let v = 0; for (let i = 0; i < len; i++) v = (v << 1) | stream[p++]; return v; };
    assert.strictEqual(read(4), 4, 'byte mode');
    const count = read(ver < 10 ? 8 : 16);
    const bytes = [];
    for (let i = 0; i < count; i++) bytes.push(read(8));
    const term = Math.min(4, stream.length - p);
    assert.strictEqual(read(term), 0, 'terminator');
    while (p % 8) assert.strictEqual(read(1), 0, 'bit padding');
    for (let pad = 0xEC; p < stream.length; pad ^= 0xEC ^ 0x11) assert.strictEqual(read(8), pad, 'pad codeword');
    return { text: Buffer.from(bytes).toString('utf8'), level, mask, version: ver };
}

async function main() {
    const env0 = await environment();
    const M = env0.muse;

    // Link host and the setup text (R1.3, filled with the host and the guide).
    assert.strictEqual(M._hostOf('https://abc123.share.zrok.io'), 'abc123.share.zrok.io');
    assert.strictEqual(M._hostOf('https://Car.Example.com/mcp?x=1'), 'car.example.com');
    assert.strictEqual(M._hostOf('https://car.example.com:443/'), 'car.example.com');
    assert.strictEqual(M._hostOf('https://car.example.com:8443/x'), 'car.example.com:8443');
    assert.strictEqual(M._hostOf(' https://user:pw@car.tail1234.ts.net/'), 'car.tail1234.ts.net');
    assert.strictEqual(M._hostOf('https://[fd7a:115c::1]:8443'), '[fd7a:115c::1]:8443');
    for (const bad of ['', null, undefined, 'car.example.com', 'ftp://car.example.com', 'javascript:alert(1)',
        'https://<b>x</b>', 'https://car_example.com', 'https://']) {
        assert.strictEqual(M._hostOf(bad), '', String(bad));
    }
    assert.strictEqual(M._mcpUrl('car.example.com'), 'https://car.example.com/mcp');
    assert.strictEqual(M._mcpUrl(''), '');
    const R13 = [
        'Connect my OverDrive car to Muse.',
        '- My car\'s stable hostname is: {host}',
        '- MCP endpoint: https://{host}/mcp (stateless JSON over POST, no SSE, no sessions)',
        '- Auth: Bearer token. I\'ll paste it in your secure entry page — never ask me to put it in chat.',
        '- First read the guide at https://overdrive-5lc.pages.dev/guide/muse/ and save it as your connector doc for this car.',
        '- Verify with get_health. If a reply lacks the X-OverDrive: 1 header (for example an HTML 502), the car is offline or asleep — tell me that, don\'t retry in a loop.',
        '- Read-only tools are always available. Control tools only work if I enabled "Allow vehicle control" for Muse in the car and my token has the control scope; if a control call is refused, tell me why instead of retrying.'
    ].join('\n');
    const expected = R13.split('{host}').join('car.example.com');
    assert.strictEqual(M._setupPrompt('car.example.com'), expected, 'setup text from the catalog');
    assert.strictEqual(lookup('muse.setup_prompt').split('{guide}').join(GUIDE).split('{host}').join('car.example.com'), expected);
    {
        // Before the catalog loads the built-in text is the same.
        const raw = { window: {}, document: {}, navigator: {} };
        raw.window = raw;
        vm.runInNewContext(museSource, raw);
        assert.strictEqual(raw.BYD.muse._setupPrompt('car.example.com'), expected, 'built-in setup text');
        assert.strictEqual(raw.BYD.muse._setupPrompt('h.example', 'https://example.org/g/'),
            expected.split('car.example.com').join('h.example').replace(GUIDE, 'https://example.org/g/'));
    }

    // Relative times.
    const now = 1766100000;
    const rel = s => M._relTime(s, now);
    assert.strictEqual(rel(0), '');
    assert.strictEqual(rel(undefined), '');
    assert.strictEqual(rel(now - 59), 'just now');
    assert.strictEqual(rel(now + 300), 'just now', 'a clock ahead of the car');
    assert.strictEqual(rel(now - 60), '1 min ago');
    assert.strictEqual(rel(now - 3599), '59 min ago');
    assert.strictEqual(rel(now - 3600), '1 h ago');
    assert.strictEqual(rel(now - 86399), '23 h ago');
    assert.strictEqual(rel(now - 86400), '1 d ago');
    assert.strictEqual(rel(now - 40 * 86400), '40 d ago');
    assert.strictEqual(M._entrySec({ t: now }), now);
    assert.strictEqual(M._entrySec({ t: now * 1000 + 999 }), now, 'milliseconds');
    assert.strictEqual(M._entrySec({}), 0);

    // Outcome chips.
    const chip = e => { const o = M._outcome(e); return [o.kind, o.cls, o.label]; };
    assert.deepStrictEqual(chip({ ok: true }), ['ok', 'active', 'OK']);
    assert.deepStrictEqual(chip({ ok: false, code: 'control_disabled' }), ['refused', 'inactive', 'Control off']);
    assert.deepStrictEqual(chip({ ok: false, code: 'scope_denied' }), ['refused', 'inactive', 'Read-only token']);
    assert.deepStrictEqual(chip({ ok: false, code: 'stepup_required' }), ['refused', 'inactive', 'Face ID / fingerprint lock']);
    assert.deepStrictEqual(chip({ ok: false, code: 'rate_limited' }), ['refused', 'inactive', 'Too many calls']);
    assert.deepStrictEqual(chip({ ok: false, code: 'disabled' }), ['refused', 'inactive', 'Switched off']);
    assert.deepStrictEqual(chip({ ok: false, code: 'car_asleep' }), ['warn', 'inactive', 'Car asleep']);
    assert.deepStrictEqual(chip({ ok: false, code: 'busy' }), ['warn', 'inactive', 'Busy']);
    assert.deepStrictEqual(chip({ ok: false, code: 'failed' }), ['error', 'errored', 'Car refused']);
    assert.deepStrictEqual(chip({ ok: false, code: 'internal' }), ['error', 'errored', 'Error']);
    assert.deepStrictEqual(chip({ ok: false, code: '<img src=x>!' }), ['error', 'errored', 'imgsrcx']);
    assert.deepStrictEqual(chip({ ok: false }), ['error', 'errored', 'Error']);
    assert.deepStrictEqual(chip({ ok: false, code: '__proto__' }), ['error', 'errored', '__proto__']);
    assert.deepStrictEqual(chip(null), ['error', 'errored', 'Error']);
    // Refusals before a token is checked (m "http").
    for (const [code, label] of [['off_link', 'Not the HTTPS link'], ['too_large', 'Request too large'],
        ['origin', 'Web page blocked'], ['invalid_token', 'Wrong token'], ['rate_limited', 'Too many calls'],
        ['disabled', 'Switched off']]) {
        assert.deepStrictEqual(chip({ m: 'http', ok: false, code }), ['refused', 'inactive', label], code);
    }
    // Log text agents can influence: no control or direction-override characters, clipped.
    const RLO = String.fromCharCode(0x202e), ZWSP = String.fromCharCode(0x200b), LSEP = String.fromCharCode(0x2028);
    assert.strictEqual(M._plain('a' + RLO + 'b' + ZWSP + 'c\n\td' + LSEP + 'e' + String.fromCharCode(0), 50), 'a b c d e');
    assert.strictEqual(M._plain('x'.repeat(10), 5), 'xxxx…');
    assert.strictEqual(M._plain(null, 5), '');
    assert.strictEqual(M._plain({ toString() { return 'x'; } }, 5), '', 'only strings');

    // Activity filter and titles.
    const entries = [
        { tool: 'set_climate' }, { tool: 'get_location' }, { m: 'initialize' }, null, 'x',
        { tool: '__proto__' }, { tool: 'constructor' }, { tool: 'lock_car' }, { tool: 'future_control' }
    ];
    assert.strictEqual(M._filterAudit(entries, false, TOOLS).length, 7, 'non-objects dropped');
    assert.deepStrictEqual(M._filterAudit(entries, true, TOOLS).map(e => e.tool), ['set_climate', 'lock_car']);
    assert.deepStrictEqual(M._filterAudit(entries, true, null).map(e => e.tool), ['set_climate', 'lock_car'], 'fixed names before /tools');
    const withFuture = TOOLS.concat([{ name: 'future_control', title: 'Future', scope: 'control' }]);
    assert.deepStrictEqual(M._filterAudit(entries, true, withFuture).map(e => e.tool), ['set_climate', 'lock_car', 'future_control']);
    assert.deepStrictEqual(M._filterAudit(entries, true, [{ name: 'lock_car', scope: 'read' }]).map(e => e.tool), ['set_climate']);
    assert.strictEqual(M._actionTitle({ tool: 'set_climate' }, TOOLS), 'Climate');
    assert.strictEqual(M._actionTitle({ tool: 'get_event_snapshot' }, TOOLS), 'Event still', 'localized title wins');
    assert.strictEqual(M._actionTitle({ tool: 'future_control' }, withFuture), 'Future', 'server title for a new tool');
    assert.strictEqual(M._actionTitle({ tool: 'odd' }, null), 'odd');
    assert.strictEqual(M._actionTitle({ tool: '../../x"y' }, null), 'xy', 'an agent-made name stays text');
    assert.strictEqual(M._actionTitle({ tool: '__proto__' }, null), '__proto__');
    assert.strictEqual(M._actionTitle({ m: 'initialize' }, TOOLS), 'Connected');
    assert.strictEqual(M._actionTitle({ m: 'tools/list' }, TOOLS), 'Listed the tools');
    assert.strictEqual(M._actionTitle({ m: 'http', ok: false, code: 'origin' }, TOOLS), 'Refused request');
    assert.strictEqual(M._actionTitle({}, TOOLS), 'Request');
    assert.strictEqual(M._summaryText({ enabled: false, tokens: [{}, {}] }), 'Off');
    assert.strictEqual(M._summaryText({ enabled: true, tokens: [] }), 'On · no tokens');
    assert.strictEqual(M._summaryText({ enabled: true, tokens: [{}] }), 'On · 1 token');
    assert.strictEqual(M._summaryText({ enabled: true, tokens: [{}, {}, {}] }), 'On · 3 tokens');

    // Every muse.* key the script asks for is in en.json, with the script's own English.
    const keyRe = /\bt\('(muse\.[a-z_.]+)',\s*(?:'((?:[^'\\]|\\.)*)'|"((?:[^"\\]|\\.)*)"|[A-Z_]+)/g;
    let km, keys = 0;
    while ((km = keyRe.exec(museSource))) {
        keys++;
        const value = lookup(km[1]);
        assert.strictEqual(typeof value, 'string', 'en.json has ' + km[1]);
        const fallback = km[2] !== undefined ? km[2].replace(/\\'/g, '\'') : km[3];
        if (fallback !== undefined) assert.strictEqual(fallback, value, km[1]);
    }
    assert.ok(keys > 60, 'keys checked');
    // The outcome chips' table: [kind, key, English].
    const codeRe = /\['(?:refused|warn|error)', '(muse\.[a-z_]+)', '((?:[^'\\]|\\.)*)'\]/g;
    let cm, codes = 0;
    while ((cm = codeRe.exec(museSource))) {
        codes++;
        assert.strictEqual(cm[2].replace(/\\'/g, '\''), lookup(cm[1]), cm[1]);
    }
    assert.ok(codes >= 18, 'outcome codes checked: ' + codes);
    for (const t of TOOLS) {
        assert.strictEqual(typeof lookup('muse.tool.' + t.name), 'string', t.name);
        assert.strictEqual(typeof lookup('muse.tool_desc.' + t.name), 'string', t.name);
    }
    assert.strictEqual(lookup('notif.category_labels.remote_agent'), 'Agent actions');
    // Every id the script reaches is on its page (the summary line is the Sessions page's).
    const sessionsHtml = fs.readFileSync(path.join(web, 'local/sessions.html'), 'utf8');
    const idRe = /(?:\$|show|on)\('(muse[A-Za-z0-9]+)'/g;
    let im;
    while ((im = idRe.exec(museSource))) {
        if (im[1] === 'museSummary') assert.ok(sessionsHtml.indexOf('id="museSummary"') > 0, 'sessions.html has #museSummary');
        else assert.ok(env0.doc.getElementById(im[1]), 'muse.html has #' + im[1]);
    }

    // QR: a token-sized code, all versions and levels, every mask, read back independently.
    {
        const token = newToken();
        const qr = M._qrEncode(token, 'M');
        assert.deepStrictEqual([qr.version, qr.size, qr.level], [4, 33, 'M'], 'a token is a 33x33 code');
        assert.strictEqual(decodeQr(qr).text, token);
        for (let mask = 0; mask < 8; mask++) {
            const forced = M._qrEncode(token, 'M', mask);
            const got = decodeQr(forced);
            assert.deepStrictEqual([got.text, got.mask], [token, mask], 'mask ' + mask);
        }
        const versions = new Set(), levels = new Set();
        const caps = { L: 271, M: 213, Q: 151, H: 119 };
        for (const level of ['L', 'M', 'Q', 'H']) {
            for (const len of [1, 10, 17, 30, 47, 60, 90, 119, 151, 213, 271]) {
                if (len > caps[level]) {
                    assert.strictEqual(M._qrEncode('x'.repeat(len), level), null, 'too long for version 10');
                    continue;
                }
                const text = crypto.randomBytes(len).toString('base64url').slice(0, len);
                const code = M._qrEncode(text, level);
                const got = decodeQr(code);
                assert.strictEqual(got.text, text, level + ' ' + len);
                assert.ok('LMQH'.indexOf(got.level) >= 'LMQH'.indexOf(level), 'never below the asked level');
                versions.add(got.version);
                levels.add(got.level);
            }
        }
        assert.strictEqual(versions.size, 10, 'versions 1-10 covered: ' + [...versions].sort((a, b) => a - b));
        assert.strictEqual(levels.size, 4);
        assert.strictEqual(M._qrEncode('x'.repeat(272), 'L'), null);
        assert.strictEqual(decodeQr(M._qrEncode('Grüße ✓', 'M')).text, 'Grüße ✓', 'UTF-8');
        // The SVG path covers exactly the dark modules, offset by the quiet zone.
        const path = M._qrPath(qr, 4);
        let darkCount = 0, runs = 0;
        qr.modules.forEach(row => row.forEach(v => { if (v) darkCount++; }));
        path.replace(/M(\d+) (\d+)h(\d+)v1h-(\d+)z/g, (all, x, y, w, back) => {
            assert.strictEqual(w, back);
            assert.ok(+x >= 4 && +y >= 4 && +x + +w <= qr.size + 4);
            runs += +w;
            return '';
        });
        assert.strictEqual(runs, darkCount);
        assert.strictEqual(path.replace(/M\d+ \d+h\d+v1h-\d+z/g, ''), '', 'path has only runs');
    }

    // ---- Page flow ----
    {
        const env = await environment();
        const { $, car } = env;
        env.muse.init();
        assert.strictEqual($('museHeroTitle').textContent, 'Checking Muse…');
        assert.strictEqual($('museTokensLoading').hidden, false);
        await settle();
        assert.deepStrictEqual(env.requests.map(r => r.method + ' ' + r.url),
            ['GET /api/mcp/status', 'GET /api/mcp/tools', 'GET /api/mcp/audit?limit=200']);
        assert.deepStrictEqual(env.timers.map(t => t[1]), [30000]);
        assert.strictEqual($('museHeroTitle').textContent, 'Muse is switched off');
        assert.strictEqual($('museBadge').textContent, 'OFF');
        assert.strictEqual($('museBadge').classList.contains('inactive'), true);
        assert.strictEqual($('museEnabled').checked, false);
        assert.strictEqual($('museEnabled').disabled, false);
        assert.strictEqual($('museControl').disabled, true, 'control waits for the master switch');
        assert.strictEqual($('museControlOffHint').hidden, false);
        assert.strictEqual($('museLockNote').hidden, true);
        assert.strictEqual($('museStatTokens').textContent, '0 of 10');
        assert.strictEqual($('museEndpoint').textContent, 'https://car.example.com/mcp');
        assert.strictEqual($('museLinkKind').textContent, 'Cloudflare');
        assert.strictEqual($('museLinkUnstable').hidden, true);
        assert.strictEqual($('museTokensEmpty').hidden, false);
        assert.strictEqual($('museCreateBtn').disabled, false);
        assert.strictEqual($('museToolsRead').children.length, 12);
        assert.strictEqual($('museToolsControl').children.length, 10);
        assert.strictEqual($('museToolsControlGroup').classList.contains('is-off'), true);
        assert.strictEqual($('museToolsRead').children[0].children[0].textContent, 'Vehicle status');
        assert.strictEqual($('museLimits').textContent, 'Limits: 60 reads, 12 controls and 6 camera stills a minute.');
        assert.strictEqual($('museGuideLink').href, GUIDE);

        // Activity: newest first, titles from the catalog, outcome chips, relative times within a day.
        const rows = $('museAuditList').children;
        assert.strictEqual(rows.length, 7);
        const head = r => [r.children[0].children[0].textContent, r.children[0].children[1].textContent, r.children[0].children[1].className];
        assert.deepStrictEqual(head(rows[0]), ['Climate', 'OK', 'status-badge active']);
        assert.deepStrictEqual(head(rows[2]), ['Lock the car', 'Control off', 'status-badge inactive']);
        assert.deepStrictEqual(head(rows[3]), ['Connected', 'OK', 'status-badge active']);
        assert.deepStrictEqual(head(rows[4]), ['Refused request', 'Wrong token', 'status-badge inactive']);
        assert.strictEqual(rows[0].children[1].textContent, 'Climate on, 21 °C');
        assert.strictEqual(rows[0].children[2].textContent, 'just now · Phone · Cloudflare');
        assert.strictEqual(rows[1].children[2].textContent, '2 h ago · Phone · Cloudflare', 'millisecond times');
        assert.ok(/ · Laptop · zrok$/.test(rows[2].children[1].textContent), 'older rows show the date');
        assert.ok(/[^·] · zrok$/.test(rows[4].children[1].textContent) && rows[4].children.length === 2, 'no label, no summary');
        // Agent text is a plain text node: no elements, no direction override, unknown links left out.
        const hostile = rows[5].children[1];
        assert.strictEqual(hostile.className, 'muse-log-summary');
        assert.strictEqual(hostile.children.length, 0);
        assert.strictEqual(hostile.textContent, '<img src=x onerror=alert(1)> gro.live');
        assert.ok(/ · Evil name$/.test(rows[5].children[2].textContent), rows[5].children[2].textContent);
        assert.ok(env.doc.made.every(e => e.tagName !== 'IMG'), 'no element made from log text');
        assert.ok(/ · Muse · On the car$/.test(rows[6].children[1].textContent), 'unnamed token, the car itself: ' + rows[6].children[1].textContent);
        assert.strictEqual(rows[6].children.length, 2, 'a null summary adds nothing');
        $('museAuditFilter').checked = true;
        $('museAuditFilter').fire('change');
        assert.deepStrictEqual(Array.from($('museAuditList').children, head).map(h => h[0]), ['Climate', 'Lock the car']);
        assert.strictEqual($('museAuditFilterChip').classList.contains('active'), true);
        $('museAuditFilter').checked = false;
        $('museAuditFilter').fire('change');
        assert.strictEqual($('museAuditList').children.length, 7);

        // Master switch on; then a step-up the owner cancels leaves control off with the sheet's words.
        $('museEnabled').checked = true;
        $('museEnabled').fire('change');
        assert.strictEqual($('museEnabled').disabled, true, 'busy while saving');
        await settle();
        assert.deepStrictEqual(env.requests[3].body, { enabled: true });
        assert.strictEqual($('museHeroTitle').textContent, 'Muse can connect');
        assert.strictEqual($('museBadge').textContent, 'ON');
        assert.strictEqual($('museControl').disabled, false);
        assert.deepStrictEqual(env.toasts.pop(), ['success', 'Muse can connect']);
        car.next['POST /api/mcp/settings'] = () => [403, { success: false, ok: false, code: 'step_up_cancelled',
            error: 'Cancelled. The action wasn\'t sent.', message: 'Cancelled. The action wasn\'t sent.' }];
        $('museControl').checked = true;
        $('museControl').fire('change');
        await settle();
        assert.deepStrictEqual(env.requests[4].body, { allowControl: true });
        assert.strictEqual($('museControl').checked, false, 'switch goes back');
        assert.strictEqual($('museControl').disabled, false);
        assert.deepStrictEqual(env.toasts.pop(), ['error', 'Cancelled. The action wasn\'t sent.']);

        // Create a control token: shown once with its QR and the filled setup text.
        $('museLabel').value = '  Muse   on my phone ';
        env.doc.getElementsByName('museScope').forEach(r => { r.checked = r.value === 'control'; });
        $('museExpiry').value = '30';
        $('museCreateBtn').fire('click');
        assert.strictEqual($('museCreateBtn').disabled, true, 'busy while creating');
        await settle();
        const create = env.requests.filter(r => r.url === '/api/mcp/tokens')[0];
        assert.deepStrictEqual(create.body, { label: 'Muse on my phone', scope: 'control', expiresInDays: 30 });
        const token = car.made[0];
        assert.strictEqual($('museCreated').hidden, false);
        assert.strictEqual($('museCreatedTitle').textContent, 'Token for Muse on my phone');
        assert.strictEqual(env.doc.activeElement, $('museCreatedTitle'), 'focus moves to the new token');
        assert.strictEqual($('museToken').textContent, token);
        assert.strictEqual($('museQrBox').hidden, false);
        const svg = $('museQr').children[0];
        assert.strictEqual(svg.tagName, 'SVG');
        assert.strictEqual(svg.getAttribute('aria-label'), 'QR code of the token');
        assert.strictEqual(svg.getAttribute('viewBox'), '0 0 41 41');
        assert.strictEqual(decodeQr(M._qrEncode(token, 'M')).text, token);
        assert.strictEqual(svg.children[1].getAttribute('d'), M._qrPath(M._qrEncode(token, 'M'), 4), 'the drawn code is the token');
        assert.strictEqual($('musePrompt').textContent, expected);
        assert.strictEqual($('musePrompt').textContent.indexOf(token), -1, 'setup text never holds the token');
        assert.strictEqual($('musePromptBox').hidden, false);
        assert.strictEqual($('musePromptNoLink').hidden, true);
        assert.strictEqual($('museCreatedUnstable').hidden, true);
        assert.strictEqual($('museCreatedOff').hidden, true);
        assert.strictEqual($('museCreatedReadOnly').hidden, false, 'control is still off');
        assert.strictEqual($('museLabel').value, '');
        assert.strictEqual($('museTokenList').children.length, 1);
        const tokenRow = $('museTokenList').children[0];
        assert.ok(tokenRow.textContent.indexOf('Muse on my phone') === 0);
        assert.ok(tokenRow.textContent.indexOf('Read + control') > 0);
        assert.ok(tokenRow.textContent.indexOf('Not used yet') > 0);
        assert.strictEqual($('museStatTokens').textContent, '1 of 10');
        $('museTokenCopy').fire('click');
        $('musePromptCopy').fire('click');
        $('museEndpointCopy').fire('click');
        await settle();
        assert.deepStrictEqual(env.clipboard, [token, expected, 'https://car.example.com/mcp']);
        assert.deepStrictEqual(env.toasts.slice(-3).map(t => t[1]), ['Token copied', 'Setup text copied', 'Link copied']);
        $('museDoneBtn').fire('click');
        assert.strictEqual($('museCreated').hidden, true);
        assert.strictEqual($('museToken').textContent, '');
        assert.strictEqual($('museQr').children.length, 0);
        assert.strictEqual(env.doc.activeElement, $('museLabel'));
        assert.strictEqual(env.pageText().indexOf(token), -1, 'Done leaves no trace of the token');

        // Page hide clears a token that is still showing.
        $('museCreateBtn').fire('click');
        await settle();
        const second = car.made[1];
        assert.strictEqual($('museToken').textContent, second);
        assert.strictEqual(create.body.label, 'Muse on my phone');
        assert.strictEqual(env.requests.filter(r => r.url === '/api/mcp/tokens')[1].body.label, '', 'an empty name stays empty');
        assert.strictEqual($('museCreatedTitle').textContent, 'Token for Muse');
        assert.ok($('museTokenList').children[1].textContent.indexOf('Muse') === 0, 'shown with the default name');
        env.winListeners.pagehide.forEach(fn => fn({}));
        assert.strictEqual($('museCreated').hidden, true);
        assert.strictEqual(env.pageText().indexOf(second), -1, 'page hide leaves no trace of the token');

        // A full list: Create is off and a 409 says why.
        car.next['POST /api/mcp/tokens'] = () => [409, { success: false, error: 'full' }];
        $('museCreateBtn').fire('click');
        await settle();
        assert.deepStrictEqual(env.toasts.pop(), ['error', 'You have the most tokens allowed (10). Revoke one to create another.']);

        // Revoke one, then all.
        assert.strictEqual($('museTokenList').children.length, 2);
        const firstId = car.tokens[0].id;
        $('museTokenList').children[0].children[1].children[0].fire('click');
        await settle();
        assert.deepStrictEqual(env.requests.filter(r => r.url === '/api/mcp/tokens/revoke').map(r => r.body), [{ id: firstId }]);
        assert.strictEqual($('museTokenList').children.length, 1);
        assert.deepStrictEqual(env.toasts.filter(t => t[1] === 'Token revoked').length, 1);
        $('museRevokeAllBtn').fire('click');
        await settle();
        assert.strictEqual($('museTokenList').children.length, 0);
        assert.strictEqual($('museTokensEmpty').hidden, false);
        assert.strictEqual($('museRevokeAllRow').hidden, true);

        // Clear the activity.
        $('museAuditClear').fire('click');
        await settle();
        assert.strictEqual($('museAuditList').children.length, 0);
        assert.strictEqual($('museAuditEmpty').hidden, false);
        assert.strictEqual($('museAuditClear').disabled, true);

        // No token in a log, a URL or a request body.
        const seen = JSON.stringify(env.logs) + JSON.stringify(env.requests.map(r => r.url + ' ' + (r.raw || '')));
        for (const tok of car.made) assert.strictEqual(seen.indexOf(tok), -1, 'token leaked');
    }

    // Access off with control left on: control can still be turned off, and then waits for access to go on.
    {
        const env = await environment({ allowControl: true });
        const { $ } = env;
        env.muse.init();
        await settle();
        assert.strictEqual($('museEnabled').checked, false);
        assert.strictEqual($('museControl').checked, true);
        assert.strictEqual($('museControl').disabled, false, 'on: it can be turned off');
        assert.strictEqual($('museControlOffHint').hidden, true);
        $('museControl').checked = false;
        $('museControl').fire('change');
        await settle();
        assert.deepStrictEqual(env.requests.filter(r => r.url === '/api/mcp/settings').map(r => r.body), [{ allowControl: false }]);
        assert.strictEqual($('museControl').checked, false);
        assert.strictEqual($('museControl').disabled, true, 'off: turning it on waits for access');
        assert.strictEqual($('museControlOffHint').hidden, false);
        // Static text (hydrated from the catalog on the real page).
        assert.strictEqual(lookup('muse.control_off_hint'), 'To turn this on, first turn on Allow Muse to connect.');
        assert.ok(pageHtml.indexOf('data-i18n="muse.control_off_hint">To turn this on, first turn on Allow Muse to connect.<') > 0);
        assert.deepStrictEqual(env.toasts.pop(), ['success', 'Vehicle control off']);
    }

    // A revoke that fails keeps the row and reads the list again; a 404 means it is already gone.
    {
        const env = await environment();
        const { $, car } = env;
        env.muse.init();
        await settle();
        for (let i = 0; i < 2; i++) {
            $('museCreateBtn').fire('click');
            await settle();
            $('museDoneBtn').fire('click');
        }
        assert.strictEqual($('museTokenList').children.length, 2);
        const statusReads = () => env.requests.filter(r => r.url === '/api/mcp/status').length;
        let reads = statusReads();
        car.next['POST /api/mcp/tokens/revoke'] = () => [503, { success: false, error: 'The change wasn\'t saved.' }];
        $('museTokenList').children[0].children[1].children[0].fire('click');
        await settle();
        assert.strictEqual($('museTokenList').children.length, 2, 'the row stays');
        assert.strictEqual($('museTokenList').children[0].children[1].children[0].disabled, false);
        assert.deepStrictEqual(env.toasts.pop(), ['error', 'The change wasn\'t saved.']);
        assert.ok(statusReads() > reads, 'read again after a failure');
        // Revoked elsewhere: the car answers 404, and the row goes at once (the re-read fails here).
        reads = statusReads();
        const gone = car.tokens[0].id;
        car.tokens = car.tokens.filter(x => x.id !== gone);
        car.next['POST /api/mcp/tokens/revoke'] = () => [404, { success: false, error: 'That token isn\'t there.' }];
        car.next['GET /api/mcp/status'] = () => [500, { success: false }];
        $('museTokenList').children[0].children[1].children[0].fire('click');
        await settle();
        assert.deepStrictEqual(env.requests.filter(r => r.url === '/api/mcp/tokens/revoke').map(r => r.body.id), [gone, gone]);
        assert.strictEqual($('museTokenList').children.length, 1, 'dropped on 404');
        assert.ok($('museTokenList').textContent.indexOf('Muse') === 0);
        assert.deepStrictEqual(env.toasts.pop(), ['info', 'That token was already revoked.']);
        assert.ok(statusReads() > reads, 'read again after a 404');
        // Revoke all that fails reads the list again too.
        reads = statusReads();
        car.next['POST /api/mcp/tokens/revoke-all'] = () => [503, { success: false, error: 'The change wasn\'t saved.' }];
        $('museRevokeAllBtn').fire('click');
        await settle();
        assert.strictEqual($('museTokenList').children.length, 1);
        assert.strictEqual($('museRevokeAllBtn').disabled, false);
        assert.ok(statusReads() > reads, 'read again after revoke all fails');
    }

    // "Can control the car" on each token, and the warning when control is allowed but no token may use it.
    {
        const env = await environment({ allowControl: true });
        const { $, car, doc } = env;
        env.muse.init();
        await settle();
        // No token yet: the warning says to pick Read + control when creating one; its link goes to that choice.
        assert.strictEqual($('museNoControlToken').hidden, false);
        assert.strictEqual($('museNoControlNone').hidden, false);
        assert.strictEqual($('museNoControlSome').hidden, true);
        $('museNoControlLink').fire('click');
        assert.strictEqual(doc.scrolledTo, $('museScopeLabel'));
        assert.strictEqual(doc.activeElement.value, 'control', 'focus on the Read + control choice');
        // A read-only token: the warning names the switch; its link goes to the token list and its switch.
        $('museCreateBtn').fire('click');
        await settle();
        $('museDoneBtn').fire('click');
        assert.deepStrictEqual(env.requests.filter(r => r.url === '/api/mcp/tokens')[0].body.scope, 'read');
        assert.strictEqual($('museNoControlSome').hidden, false);
        assert.strictEqual($('museNoControlNone').hidden, true);
        const row = () => $('museTokenList').children[0];
        const chipText = () => row().children[0].children[0].children[1].textContent;
        const line = () => row().children[0].children[3];
        const sw = () => line().children[1].children[0];
        assert.strictEqual(line().className, 'muse-scope-line');
        assert.strictEqual(line().children[0].textContent, 'Can control the car');
        assert.strictEqual(line().children[0].getAttribute('for'), sw().id);
        assert.strictEqual(sw().type, 'checkbox');
        assert.strictEqual(sw().checked, false);
        assert.strictEqual(sw().disabled, false);
        assert.strictEqual(sw().getAttribute('aria-label'), 'Can control the car: Muse');
        assert.strictEqual(chipText(), 'Read-only');
        $('museNoControlLink').fire('click');
        assert.strictEqual(doc.scrolledTo, $('museTokensListTitle'));
        assert.strictEqual(doc.activeElement, sw(), 'focus on the token\'s switch');
        const id = car.tokens[0].id;
        const scopeBodies = () => env.requests.filter(r => r.url === '/api/mcp/tokens/scope').map(r => r.body);

        // On: the control scope goes to the car; busy while it's on its way, then the chip and the warning follow.
        let answer;
        car.next['POST /api/mcp/tokens/scope'] = body => new Promise(resolve => { answer = () => {
            car.tokens[0].scope = body.scope;
            resolve([200, { success: true, info: Object.assign({}, car.tokens[0]) }]);
        }; });
        sw().checked = true;
        sw().fire('change');
        await settle();
        assert.deepStrictEqual(scopeBodies(), [{ id, scope: 'control' }]);
        assert.strictEqual(sw().disabled, true, 'busy');
        assert.strictEqual(sw().checked, true, 'shows the asked state');
        const before = env.requests.length;
        env.timers[0][0]();
        await settle();
        assert.strictEqual(env.requests.length, before, 'no refresh while it saves');
        answer();
        await settle();
        assert.strictEqual(sw().disabled, false);
        assert.strictEqual(sw().checked, true);
        assert.strictEqual(chipText(), 'Read + control');
        assert.deepStrictEqual(env.toasts.pop(), ['success', 'Muse can now use the controls — ask Muse to reconnect so it sees them.']);
        assert.strictEqual($('museNoControlToken').hidden, true, 'a token can control now');

        // Off: back to read-only.
        sw().checked = false;
        sw().fire('change');
        await settle();
        assert.deepStrictEqual(scopeBodies()[1], { id, scope: 'read' });
        assert.strictEqual(sw().checked, false);
        assert.strictEqual(chipText(), 'Read-only');
        assert.deepStrictEqual(env.toasts.pop(), ['success', 'This token is now read-only.']);
        assert.strictEqual($('museNoControlToken').hidden, false);

        // Refused or failed: the switch goes back and the car's (or the sheet's) words show.
        for (const [status, body] of [
            [428, { success: false, code: 'step_up_required', error: 'Confirm with Face ID or fingerprint first.' }],
            [403, { success: false, ok: false, code: 'step_up_cancelled', error: 'Cancelled. The action wasn\'t sent.' }],
            [503, { success: false, error: 'The change wasn\'t saved.' }]]) {
            car.next['POST /api/mcp/tokens/scope'] = () => [status, body];
            sw().checked = true;
            sw().fire('change');
            await settle();
            assert.strictEqual(sw().checked, false, status + ' puts it back');
            assert.strictEqual(sw().disabled, false);
            assert.strictEqual(chipText(), 'Read-only');
            assert.deepStrictEqual(env.toasts.pop(), ['error', body.error], String(status));
            assert.strictEqual(car.tokens[0].scope, 'read');
        }
        assert.deepStrictEqual(scopeBodies().slice(2).map(b => b.scope), ['control', 'control', 'control']);

        // Gone on the car (revoked elsewhere): the list is read again and the row leaves.
        const reads = env.requests.filter(r => r.url === '/api/mcp/status').length;
        car.tokens = [];
        sw().checked = true;
        sw().fire('change');
        await settle();
        assert.deepStrictEqual(env.toasts.pop(), ['error', 'That token isn\'t there anymore.']);
        assert.ok(env.requests.filter(r => r.url === '/api/mcp/status').length > reads, 'read again after a 404');
        assert.strictEqual($('museTokenList').children.length, 0);
        assert.strictEqual($('museNoControlNone').hidden, false);

        // An expired row (by this page's clock) gets no switch, and doesn't count as able to control.
        car.tokens = [{ id: crypto.randomBytes(6).toString('hex'), label: 'Old', scope: 'control', createdSec: env.now - 100 * 86400,
            expiresSec: env.now - 60, lastUsedSec: 0, lastUsedLink: null }];
        $('museAuditRefresh').fire('click');
        await settle();
        assert.strictEqual($('museTokenList').children.length, 1);
        assert.strictEqual(row().children[0].children.length, 3, 'no switch on an expired token');
        assert.strictEqual($('museNoControlToken').hidden, false);
        assert.strictEqual($('museNoControlSome').hidden, true, 'no live token');

        // Control off: no warning.
        $('museControl').checked = false;
        $('museControl').fire('change');
        await settle();
        assert.strictEqual($('museNoControlToken').hidden, true);
        for (const tok of car.made) assert.strictEqual(JSON.stringify(env.logs).indexOf(tok), -1);
    }

    // Lock on, no link: the notes say so, and a new token has no setup text.
    {
        const env = await environment({ lockOn: true, endpoint: { url: null, kind: null, stable: false, note: '' } });
        const { $ } = env;
        env.muse.init();
        await settle();
        assert.strictEqual($('museLockNote').hidden, false);
        assert.strictEqual($('museLinkRow').hidden, true);
        assert.strictEqual($('museLinkNone').hidden, false);
        assert.strictEqual($('museLinkKind').hidden, true);
        $('museCreateBtn').fire('click');
        await settle();
        assert.strictEqual($('musePromptBox').hidden, true);
        assert.strictEqual($('musePromptNoLink').hidden, false);
        assert.strictEqual($('museCreatedOff').hidden, false, 'Muse is still switched off');
        assert.strictEqual($('museCreatedReadOnly').hidden, true, 'a read-only token');
        assert.deepStrictEqual(env.requests.filter(r => r.url === '/api/mcp/tokens')[0].body,
            { label: '', scope: 'read', expiresInDays: 90 }, 'defaults: read-only, 90 days');
    }

    // Only a quick tunnel runs: no endpoint, so no setup text; the card says why, with the tunnel's note.
    {
        const note = 'Quick tunnel: the address changes on every start.';
        const env = await environment({ endpoint: { url: null, kind: null, stable: false, note: '' },
            links: [{ kind: 'cloudflared', url: 'https://random-words.trycloudflare.com', stable: false, note }] });
        const { $ } = env;
        env.muse.init();
        await settle();
        assert.strictEqual($('museLinkRow').hidden, true);
        assert.strictEqual($('museLinkNone').hidden, true);
        assert.strictEqual($('museLinkUnstable').hidden, false);
        assert.strictEqual($('museLinkUnstableNote').textContent, note);
        assert.strictEqual($('museLinkUnstableNote').hidden, false);
        $('museCreateBtn').fire('click');
        await settle();
        assert.strictEqual($('musePromptBox').hidden, true);
        assert.strictEqual($('musePromptNoLink').hidden, false);
        assert.strictEqual($('musePrompt').textContent, '');
    }
    // A link the car marks unstable as the endpoint still gets the warning next to a new token.
    {
        const env = await environment({ endpoint: { url: 'https://abc.share.zrok.io/mcp', kind: 'zrok', stable: false, note: 'Public share.' } });
        const { $ } = env;
        env.muse.init();
        await settle();
        assert.strictEqual($('museLinkRow').hidden, false);
        assert.strictEqual($('museLinkUnstable').hidden, false);
        assert.strictEqual($('museLinkUnstableNote').hidden, true);
        assert.strictEqual($('museLinkNote').textContent, 'Public share.');
        $('museCreateBtn').fire('click');
        await settle();
        assert.strictEqual($('museCreatedUnstable').hidden, false);
        assert.ok($('musePrompt').textContent.indexOf('https://abc.share.zrok.io/mcp') > 0);
    }

    // The car can't be reached: error states, nothing half-drawn.
    {
        const env = await environment();
        const { $, car } = env;
        ['GET /api/mcp/status', 'GET /api/mcp/tools', 'GET /api/mcp/audit?limit=200'].forEach(k => {
            car.next[k] = () => [503, { success: false, code: 'car_unreachable', error: 'Can\'t reach the car.' }];
        });
        env.muse.init();
        await settle();
        assert.strictEqual($('museHeroTitle').textContent, 'Couldn\'t load Muse');
        assert.strictEqual($('museStatusError').hidden, false);
        assert.strictEqual($('museTokensError').hidden, false);
        assert.strictEqual($('museToolsError').hidden, false);
        assert.strictEqual($('museAuditError').hidden, false);
        assert.strictEqual($('museEnabled').disabled, true);
        assert.strictEqual($('museCreateBtn').disabled, true);
        $('museStatusRetry').fire('click');
        await settle();
        assert.strictEqual($('museHeroTitle').textContent, 'Muse is switched off');
        assert.strictEqual($('museStatusError').hidden, true);
        assert.strictEqual($('museToolsLists').hidden, false);
        assert.strictEqual($('museAuditList').children.length, 7);
    }

    // The Sessions page card and the links to the page.
    {
        const sessions = fs.readFileSync(path.join(web, 'local/sessions.html'), 'utf8');
        const daemons = fs.readFileSync(path.join(web, 'local/daemons.html'), 'utf8');
        const shell = fs.readFileSync(path.join(web, 'shared/app-shell.js'), 'utf8');
        assert.ok(sessions.indexOf('id="museSummary"') > sessions.indexOf('id="shortcutList"'), 'after Shortcut tokens');
        assert.ok(/href="muse\.html"/.test(sessions) && /shared\/muse\.js\?v=\d+/.test(sessions));
        assert.strictEqual(/shared\/muse\.js\?v=(\d+)/.exec(sessions)[1], /shared\/muse\.js\?v=(\d+)/.exec(pageHtml)[1], 'one muse.js version');
        assert.strictEqual((daemons.match(/href="muse\.html"/g) || []).length, 2, 'both tunnel cards');
        assert.ok(shell.indexOf("href: 'muse.html'") > shell.indexOf("href: 'safekeep.html'"));
        const shellVersion = /app-shell\.js\?v=(\d+)/.exec(pageHtml)[1];
        assert.ok(sessions.indexOf('app-shell.js?v=' + shellVersion) > 0, 'one shell version');
        const env = await environment();
        const line = env.doc.createElement('div');
        env.doc.byId.set('museSummary', line);
        env.car.enabled = true;
        await env.muse.refreshSummary();
        assert.strictEqual(line.textContent, 'On · no tokens');
        env.car.next['GET /api/mcp/status'] = () => [500, {}];
        await env.muse.refreshSummary();
        assert.strictEqual(line.textContent, 'Couldn\'t load the Muse status.');
    }

    console.log('muse_page_harness: all assertions passed');
}

main().catch(error => { console.error(error); process.exitCode = 1; });
