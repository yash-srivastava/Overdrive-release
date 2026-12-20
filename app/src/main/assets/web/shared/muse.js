/*
 * Muse page (muse.html) and the Muse card on the Sessions page: the agent access switches, the
 * car's link, agent tokens, what Muse can do and its activity, over /api/mcp/* (browser session).
 * A 428 from a switch or Create goes through auth.js's Face ID / fingerprint step-up and one retry.
 * A token is shown once: never logged or stored, and removed from the page on Done or page hide.
 * ES5 only: the car's WebView is Chrome 74.
 */
(function () {
    'use strict';
    var BYD = window.BYD = window.BYD || {};

    var GUIDE_URL = 'https://overdrive-5lc.pages.dev/guide/muse/';
    // The fixed control tool names, used until /api/mcp/tools answers.
    var CONTROL_TOOLS = ['set_climate', 'set_charge_limit', 'set_seat_heating', 'set_seat_ventilation',
        'set_steering_wheel_heating', 'set_sentry', 'run_automation', 'lock_car', 'set_destination',
        'cancel_destination'];
    var AUDIT_LIMIT = 200;
    var AUDIT_PAGE = 30;
    var REFRESH_MS = 30000;
    var LINK_NAMES = { zrok: 'zrok', cloudflared: 'Cloudflare', tailscale: 'Tailscale' };

    // R1.3 setup prompt; {host} and {guide} are filled in.
    var PROMPT = 'Connect my OverDrive car to Muse.\n'
        + '- My car\'s stable hostname is: {host}\n'
        + '- MCP endpoint: https://{host}/mcp (stateless JSON over POST, no SSE, no sessions)\n'
        + '- Auth: Bearer token. I\'ll paste it in your secure entry page — never ask me to put it in chat.\n'
        + '- First read the guide at {guide} and save it as your connector doc for this car.\n'
        + '- Verify with get_health. If a reply lacks the X-OverDrive: 1 header (for example an HTML 502), '
        + 'the car is offline or asleep — tell me that, don\'t retry in a loop.\n'
        + '- Read-only tools are always available. Control tools only work if I enabled "Allow vehicle control" '
        + 'for Muse in the car and my token has the control scope; if a control call is refused, tell me why '
        + 'instead of retrying.';

    // Error codes from the tools and the endpoint: [kind, i18n key, English].
    var CODES = {
        disabled: ['refused', 'muse.code_disabled', 'Switched off'],
        scope_denied: ['refused', 'muse.code_scope_denied', 'Read-only token'],
        control_disabled: ['refused', 'muse.code_control_disabled', 'Control off'],
        stepup_required: ['refused', 'muse.code_stepup_required', 'Face ID / fingerprint lock'],
        rate_limited: ['refused', 'muse.code_rate_limited', 'Too many calls'],
        invalid_token: ['refused', 'muse.code_invalid_token', 'Wrong token'],
        unauthorized: ['refused', 'muse.code_invalid_token', 'Wrong token'],
        // Refused before a token was looked at (m "http").
        off_link: ['refused', 'muse.code_off_link', 'Not the HTTPS link'],
        too_large: ['refused', 'muse.code_too_large', 'Request too large'],
        origin: ['refused', 'muse.code_origin', 'Web page blocked'],
        car_unavailable: ['warn', 'muse.code_car_unavailable', 'No car data'],
        car_asleep: ['warn', 'muse.code_car_asleep', 'Car asleep'],
        not_supported: ['warn', 'muse.code_not_supported', 'Not supported'],
        invalid_argument: ['warn', 'muse.code_invalid_argument', 'Bad request'],
        not_found: ['warn', 'muse.code_not_found', 'Not found'],
        busy: ['warn', 'muse.code_busy', 'Busy'],
        failed: ['error', 'muse.code_failed', 'Car refused'],
        not_saved: ['error', 'muse.code_not_saved', 'Not saved'],
        internal: ['error', 'muse.code_internal', 'Error']
    };
    var BADGE = { ok: 'active', refused: 'inactive', warn: 'inactive', error: 'errored' };

    function t(key, fallback, vars) {
        var v = null;
        try { v = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key, vars) : null; } catch (e) { v = null; }
        if (!v || v === key || typeof v !== 'string') v = fallback;
        if (vars) Object.keys(vars).forEach(function (n) { v = v.split('{' + n + '}').join(vars[n]); });
        return v;
    }

    function has(map, key) {
        return typeof key === 'string' && Object.prototype.hasOwnProperty.call(map, key);
    }

    function nowSec() { return Math.floor(Date.now() / 1000); }

    function positive(v) {
        var n = Number(v);
        return isFinite(n) && n > 0 ? n : 0;
    }

    // ---- Pure helpers (the harness tests these) ----

    /** Host of an http(s) link, with its port unless 443; '' for anything else. */
    function hostOf(url) {
        var m = /^https?:\/\/(?:[^\/?#@\s]*@)?([^\/?#\s]+)/i.exec(String(url == null ? '' : url).replace(/^\s+/, ''));
        if (!m) return '';
        var host = m[1].toLowerCase().replace(/:443$/, '');
        return /^(?:[a-z0-9-]+\.)*[a-z0-9-]+(?::\d{1,5})?$/.test(host) || /^\[[0-9a-f:.]+\](?::\d{1,5})?$/.test(host)
            ? host : '';
    }

    function endpointUrl(ep) {
        if (typeof ep === 'string') return ep;
        return ep && typeof ep.url === 'string' ? ep.url : '';
    }

    function mcpUrl(host) {
        return host ? 'https://' + host + '/mcp' : '';
    }

    function setupPrompt(host, guide) {
        return t('muse.setup_prompt', PROMPT, { host: host, guide: guide || GUIDE_URL });
    }

    /** "just now", "5 min ago", "3 h ago", "2 d ago"; '' when never. */
    function relTime(sec, now) {
        sec = positive(sec);
        if (!sec) return '';
        var d = Math.max(0, now - sec);
        if (d < 60) return t('muse.ago_now', 'just now');
        if (d < 3600) return t('muse.ago_min', '{n} min ago', { n: Math.floor(d / 60) });
        if (d < 86400) return t('muse.ago_h', '{n} h ago', { n: Math.floor(d / 3600) });
        return t('muse.ago_d', '{n} d ago', { n: Math.floor(d / 86400) });
    }

    /** Audit times may be epoch seconds or milliseconds. */
    function entrySec(entry) {
        var ts = positive(entry && entry.t);
        return ts > 1e11 ? Math.floor(ts / 1000) : ts;
    }

    function safeCode(code) {
        return String(code || '').replace(/[^A-Za-z0-9_]/g, '').slice(0, 32);
    }

    /** Text from the car's log, which agents can influence: no control or direction-override characters, clipped. */
    function plain(text, max) {
        var s = typeof text === 'string' ? text : '';
        s = s.replace(/[\u0000-\u001f\u007f-\u009f\u200b-\u200f\u2028-\u202e\u2060-\u2069\ufeff]/g, ' ')
            .replace(/\s+/g, ' ').replace(/^ | $/g, '');
        return s.length > max ? s.slice(0, max - 1) + '…' : s;
    }

    /** Outcome chip for an audit entry: {kind: ok|refused|warn|error, cls: status-badge class, label}. */
    function outcome(entry) {
        if (entry && entry.ok === true) return { kind: 'ok', cls: BADGE.ok, label: t('muse.outcome_ok', 'OK') };
        var code = entry && typeof entry.code === 'string' ? entry.code : '';
        var known = has(CODES, code) ? CODES[code] : null;
        var kind = known ? known[0] : 'error';
        var label = known ? t(known[1], known[2]) : (safeCode(code) || t('muse.code_internal', 'Error'));
        return { kind: kind, cls: BADGE[kind], label: label };
    }

    function controlNames(tools) {
        var names = {}, i;
        for (i = 0; i < CONTROL_TOOLS.length; i++) names[CONTROL_TOOLS[i]] = true;
        for (i = 0; tools && i < tools.length; i++) {
            if (tools[i] && typeof tools[i].name === 'string') names[tools[i].name] = tools[i].scope === 'control';
        }
        return names;
    }

    /** Newest-first entries, optionally only the control-tool calls. */
    function filterAudit(entries, controlOnly, tools) {
        var list = Array.isArray(entries) ? entries.filter(function (e) { return !!e && typeof e === 'object'; }) : [];
        if (!controlOnly) return list;
        var names = controlNames(tools);
        return list.filter(function (e) { return typeof e.tool === 'string' && names[e.tool] === true; });
    }

    /** What an audit entry did: the tool's title, or the method when it isn't a tool call. */
    function actionTitle(entry, tools) {
        var name = entry && typeof entry.tool === 'string' ? entry.tool : '';
        if (name) return toolTitle(name, tools);
        var m = entry && typeof entry.m === 'string' ? entry.m : '';
        if (m === 'initialize') return t('muse.method_initialize', 'Connected');
        if (m === 'tools/list') return t('muse.method_tools_list', 'Listed the tools');
        if (m === 'http') return t('muse.method_http', 'Refused request');
        return safeCode(m.replace(/\//g, '_')) || t('muse.method_unknown', 'Request');
    }

    function toolTitle(name, tools) {
        // Audit entries can carry a name an agent made up: never use it as a catalog path.
        if (!/^[a-z][a-z0-9_]{2,47}$/.test(String(name))) return safeCode(name) || t('muse.method_unknown', 'Request');
        var server = '';
        for (var i = 0; tools && i < tools.length; i++) {
            if (tools[i] && tools[i].name === name && typeof tools[i].title === 'string') server = tools[i].title;
        }
        return t('muse.tool.' + name, server || name);
    }

    function linkName(kind) {
        if (kind === 'local') return t('muse.link_local', 'On the car');
        return has(LINK_NAMES, kind) ? LINK_NAMES[kind] : '';
    }

    // ---- QR code (ISO/IEC 18004): byte mode, versions 1-10, enough for a token. ----
    // Tables by level L, M, Q, H, then version 1-10.
    var QR_EC_PER_BLOCK = [
        [7, 10, 15, 20, 26, 18, 20, 24, 30, 18],
        [10, 16, 26, 18, 24, 16, 18, 22, 22, 26],
        [13, 22, 18, 26, 18, 24, 18, 22, 20, 24],
        [17, 28, 22, 16, 22, 28, 26, 26, 24, 28]
    ];
    var QR_BLOCKS = [
        [1, 1, 1, 1, 1, 2, 2, 2, 2, 4],
        [1, 1, 1, 2, 2, 4, 4, 4, 5, 5],
        [1, 1, 2, 2, 4, 4, 6, 6, 8, 8],
        [1, 1, 2, 4, 4, 4, 5, 6, 8, 8]
    ];
    var QR_LEVELS = ['L', 'M', 'Q', 'H'];
    var QR_FORMAT = [1, 0, 3, 2];

    function qrRawModules(ver) {
        var n = (16 * ver + 128) * ver + 64;
        if (ver >= 2) {
            var align = Math.floor(ver / 7) + 2;
            n -= (25 * align - 10) * align - 55;
            if (ver >= 7) n -= 36;
        }
        return n;
    }

    function qrDataCodewords(ver, level) {
        return Math.floor(qrRawModules(ver) / 8) - QR_EC_PER_BLOCK[level][ver - 1] * QR_BLOCKS[level][ver - 1];
    }

    function rsMul(x, y) {
        var z = 0;
        for (var i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * 0x11D);
            z ^= ((y >>> i) & 1) * x;
        }
        return z;
    }

    function rsDivisor(degree) {
        var result = [], root = 1, i, j;
        for (i = 0; i < degree - 1; i++) result.push(0);
        result.push(1);
        for (i = 0; i < degree; i++) {
            for (j = 0; j < result.length; j++) {
                result[j] = rsMul(result[j], root);
                if (j + 1 < result.length) result[j] ^= result[j + 1];
            }
            root = rsMul(root, 0x02);
        }
        return result;
    }

    function rsRemainder(data, divisor) {
        var result = [], i, j, factor;
        for (i = 0; i < divisor.length; i++) result.push(0);
        for (i = 0; i < data.length; i++) {
            factor = data[i] ^ result.shift();
            result.push(0);
            for (j = 0; j < divisor.length; j++) result[j] ^= rsMul(divisor[j], factor);
        }
        return result;
    }

    function utf8Bytes(text) {
        var s;
        try { s = unescape(encodeURIComponent(String(text))); } catch (e) { return null; }
        var out = [];
        for (var i = 0; i < s.length; i++) out.push(s.charCodeAt(i));
        return out;
    }

    function qrAlignment(ver, size) {
        if (ver === 1) return [];
        var count = Math.floor(ver / 7) + 2;
        var step = Math.floor((ver * 8 + count * 3 + 5) / (count * 4 - 4)) * 2;
        var result = [6];
        for (var pos = size - 7; result.length < count; pos -= step) result.splice(1, 0, pos);
        return result;
    }

    function qrMasked(mask, x, y) {
        switch (mask) {
            case 0: return (x + y) % 2 === 0;
            case 1: return y % 2 === 0;
            case 2: return x % 3 === 0;
            case 3: return (x + y) % 3 === 0;
            case 4: return (Math.floor(x / 3) + Math.floor(y / 2)) % 2 === 0;
            case 5: return x * y % 2 + x * y % 3 === 0;
            case 6: return (x * y % 2 + x * y % 3) % 2 === 0;
            default: return ((x + y) % 2 + x * y % 3) % 2 === 0;
        }
    }

    function qrPenalty(mods, size) {
        var score = 0, pass, a, b, x, y, c, color, run, hist;
        function addHistory(len, h) {
            if (h[0] === 0) len += size;
            h.pop();
            h.unshift(len);
        }
        function patterns(h) {
            var n = h[1];
            var core = n > 0 && h[2] === n && h[3] === n * 3 && h[4] === n && h[5] === n;
            return (core && h[0] >= n * 4 && h[6] >= n ? 1 : 0) + (core && h[6] >= n * 4 && h[0] >= n ? 1 : 0);
        }
        for (pass = 0; pass < 2; pass++) {
            for (a = 0; a < size; a++) {
                color = false;
                run = 0;
                hist = [0, 0, 0, 0, 0, 0, 0];
                for (b = 0; b < size; b++) {
                    c = pass === 0 ? mods[a][b] : mods[b][a];
                    if (c === color) {
                        run++;
                        if (run === 5) score += 3;
                        else if (run > 5) score++;
                    } else {
                        addHistory(run, hist);
                        if (!color) score += patterns(hist) * 40;
                        color = c;
                        run = 1;
                    }
                }
                if (color) {
                    addHistory(run, hist);
                    run = 0;
                }
                addHistory(run + size, hist);
                score += patterns(hist) * 40;
            }
        }
        for (y = 0; y < size - 1; y++) {
            for (x = 0; x < size - 1; x++) {
                c = mods[y][x];
                if (c === mods[y][x + 1] && c === mods[y + 1][x] && c === mods[y + 1][x + 1]) score += 3;
            }
        }
        var dark = 0, total = size * size;
        for (y = 0; y < size; y++) for (x = 0; x < size; x++) if (mods[y][x]) dark++;
        return score + (Math.ceil(Math.abs(dark * 20 - total * 10) / total) - 1) * 10;
    }

    /**
     * QR code for text: {size, version, level, mask, modules[y][x]} (true = dark), or null when the text
     * needs more than version 10. minLevel 'L'|'M'|'Q'|'H' (default M); a higher level is used when it
     * still fits the same version. forceMask (0-7) is for tests.
     */
    function qrEncode(text, minLevel, forceMask) {
        var bytes = utf8Bytes(text);
        if (!bytes) return null;
        var level = QR_LEVELS.indexOf(minLevel || 'M');
        if (level < 0) level = 1;
        var ver, used = 0, i, j, k;
        for (ver = 1; ver <= 10; ver++) {
            used = 4 + (ver < 10 ? 8 : 16) + bytes.length * 8;
            if (used <= qrDataCodewords(ver, level) * 8) break;
        }
        if (ver > 10) return null;
        while (level < 3 && used <= qrDataCodewords(ver, level + 1) * 8) level++;

        var bits = [];
        function put(val, len) {
            for (var n = len - 1; n >= 0; n--) bits.push((val >>> n) & 1);
        }
        put(4, 4);
        put(bytes.length, ver < 10 ? 8 : 16);
        for (i = 0; i < bytes.length; i++) put(bytes[i], 8);
        var capacity = qrDataCodewords(ver, level) * 8;
        put(0, Math.min(4, capacity - bits.length));
        put(0, (8 - bits.length % 8) % 8);
        for (var pad = 0xEC; bits.length < capacity; pad ^= 0xEC ^ 0x11) put(pad, 8);
        var data = [];
        for (i = 0; i < bits.length; i += 8) {
            var byte = 0;
            for (k = 0; k < 8; k++) byte = (byte << 1) | bits[i + k];
            data.push(byte);
        }

        // Split into blocks, add error correction, interleave.
        var blockCount = QR_BLOCKS[level][ver - 1], ecLen = QR_EC_PER_BLOCK[level][ver - 1];
        var raw = Math.floor(qrRawModules(ver) / 8);
        var shortCount = blockCount - raw % blockCount, shortLen = Math.floor(raw / blockCount);
        var divisor = rsDivisor(ecLen), blocks = [], pos = 0;
        for (i = 0; i < blockCount; i++) {
            var dat = data.slice(pos, pos + shortLen - ecLen + (i < shortCount ? 0 : 1));
            pos += dat.length;
            var ecc = rsRemainder(dat, divisor);
            if (i < shortCount) dat.push(0);
            blocks.push(dat.concat(ecc));
        }
        var codewords = [];
        for (i = 0; i < blocks[0].length; i++) {
            for (j = 0; j < blocks.length; j++) {
                if (i !== shortLen - ecLen || j >= shortCount) codewords.push(blocks[j][i]);
            }
        }

        var size = ver * 4 + 17, mods = [], fn = [];
        for (i = 0; i < size; i++) {
            mods.push([]);
            fn.push([]);
            for (j = 0; j < size; j++) {
                mods[i].push(false);
                fn[i].push(false);
            }
        }
        function set(x, y, dark) {
            mods[y][x] = dark;
            fn[y][x] = true;
        }
        function finder(cx, cy) {
            for (var dy = -4; dy <= 4; dy++) {
                for (var dx = -4; dx <= 4; dx++) {
                    var d = Math.max(Math.abs(dx), Math.abs(dy)), xx = cx + dx, yy = cy + dy;
                    if (xx >= 0 && xx < size && yy >= 0 && yy < size) set(xx, yy, d !== 2 && d !== 4);
                }
            }
        }
        function format(mask) {
            var value = QR_FORMAT[level] << 3 | mask, rem = value, n;
            for (n = 0; n < 10; n++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
            var fbits = (value << 10 | rem) ^ 0x5412;
            function bit(b) { return ((fbits >>> b) & 1) !== 0; }
            for (n = 0; n <= 5; n++) set(8, n, bit(n));
            set(8, 7, bit(6));
            set(8, 8, bit(7));
            set(7, 8, bit(8));
            for (n = 9; n < 15; n++) set(14 - n, 8, bit(n));
            for (n = 0; n < 8; n++) set(size - 1 - n, 8, bit(n));
            for (n = 8; n < 15; n++) set(8, size - 15 + n, bit(n));
            set(8, size - 8, true);
        }
        function applyMask(mask) {
            for (var y = 0; y < size; y++) {
                for (var x = 0; x < size; x++) {
                    if (!fn[y][x] && qrMasked(mask, x, y)) mods[y][x] = !mods[y][x];
                }
            }
        }

        for (i = 0; i < size; i++) {
            set(6, i, i % 2 === 0);
            set(i, 6, i % 2 === 0);
        }
        finder(3, 3);
        finder(size - 4, 3);
        finder(3, size - 4);
        var align = qrAlignment(ver, size);
        for (i = 0; i < align.length; i++) {
            for (j = 0; j < align.length; j++) {
                if ((i === 0 && j === 0) || (i === 0 && j === align.length - 1) || (i === align.length - 1 && j === 0)) continue;
                for (var ay = -2; ay <= 2; ay++) {
                    for (var ax = -2; ax <= 2; ax++) set(align[i] + ax, align[j] + ay, Math.max(Math.abs(ax), Math.abs(ay)) !== 1);
                }
            }
        }
        format(0);
        if (ver >= 7) {
            var vrem = ver;
            for (i = 0; i < 12; i++) vrem = (vrem << 1) ^ ((vrem >>> 11) * 0x1F25);
            var vbits = ver << 12 | vrem;
            for (i = 0; i < 18; i++) {
                var vdark = ((vbits >>> i) & 1) !== 0, va = size - 11 + i % 3, vb = Math.floor(i / 3);
                set(va, vb, vdark);
                set(vb, va, vdark);
            }
        }

        // Data in two-column zigzags from the bottom right, skipping the timing column.
        var bit = 0;
        for (var right = size - 1; right >= 1; right -= 2) {
            if (right === 6) right = 5;
            for (var vert = 0; vert < size; vert++) {
                for (k = 0; k < 2; k++) {
                    var x = right - k, y = ((right + 1) & 2) === 0 ? size - 1 - vert : vert;
                    if (!fn[y][x] && bit < codewords.length * 8) {
                        mods[y][x] = ((codewords[bit >>> 3] >>> (7 - (bit & 7))) & 1) !== 0;
                        bit++;
                    }
                }
            }
        }

        var best = 0;
        if (forceMask >= 0 && forceMask <= 7) {
            best = forceMask;
        } else {
            var bestScore = -1;
            for (var m = 0; m < 8; m++) {
                applyMask(m);
                format(m);
                var score = qrPenalty(mods, size);
                if (bestScore < 0 || score < bestScore) {
                    best = m;
                    bestScore = score;
                }
                applyMask(m);
            }
        }
        applyMask(best);
        format(best);
        return { size: size, version: ver, level: QR_LEVELS[level], mask: best, modules: mods };
    }

    /** SVG path of the dark modules, one subpath per horizontal run, offset by the quiet zone. */
    function qrPath(qr, quiet) {
        var d = '', x, y, run;
        for (y = 0; y < qr.size; y++) {
            for (x = 0; x < qr.size; x++) {
                if (!qr.modules[y][x]) continue;
                run = 1;
                while (x + run < qr.size && qr.modules[y][x + run]) run++;
                d += 'M' + (x + quiet) + ' ' + (y + quiet) + 'h' + run + 'v1h-' + run + 'z';
                x += run - 1;
            }
        }
        return d;
    }

    // ---- Page ----

    function $(id) { return document.getElementById(id); }

    function el(tag, cls, text) {
        var e = document.createElement(tag);
        if (cls) e.className = cls;
        if (text !== undefined) e.textContent = text;
        return e;
    }

    function clear(node) {
        if (!node) return;
        while (node.firstChild) node.removeChild(node.firstChild);
    }

    function show(id, on) {
        var node = $(id);
        if (node) node.hidden = !on;
    }

    function toast(message, kind) {
        if (BYD.utils && BYD.utils.toast) BYD.utils.toast(message, kind);
    }

    function when(sec) {
        if (!sec) return '';
        var opts = { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' };
        try {
            return new Date(sec * 1000).toLocaleString(BYD.i18n.getLang(), BYD.clock ? BYD.clock.options(opts) : opts);
        } catch (e) {
            return new Date(sec * 1000).toLocaleString();
        }
    }

    function day(sec) {
        if (!sec) return '';
        try {
            return new Date(sec * 1000).toLocaleDateString(BYD.i18n.getLang(), { day: 'numeric', month: 'short', year: 'numeric' });
        } catch (e) {
            return new Date(sec * 1000).toLocaleDateString();
        }
    }

    function call(path, method, payload) {
        var options = { method: method, cache: 'no-store', headers: {} };
        if (payload) {
            options.headers['Content-Type'] = 'application/json';
            options.body = JSON.stringify(payload);
        }
        return BYDAuth.fetch(path, options).then(function (r) {
            return r.json().catch(function () { return null; }).then(function (data) {
                if (!r.ok || !data || data.success !== true) {
                    var message = data && (data.error || data.message);
                    var err = new Error(typeof message === 'string' && message ? message : 'HTTP ' + r.status);
                    err.status = r.status;
                    err.server = typeof message === 'string' && message !== '';
                    throw err;
                }
                return data;
            });
        });
    }

    /** The car's or the step-up sheet's own words when there are any, else ours. */
    function errorText(e, fallback) {
        return e && e.server ? e.message : fallback;
    }

    function copyText(text, okMessage) {
        if (!text) return Promise.resolve(false);
        function fallback() {
            var ta = document.createElement('textarea');
            ta.value = text;
            ta.setAttribute('readonly', '');
            ta.style.position = 'fixed';
            ta.style.top = '-1000px';
            ta.style.opacity = '0';
            document.body.appendChild(ta);
            try {
                ta.select();
                if (!document.execCommand('copy')) throw new Error('copy failed');
            } finally {
                ta.value = '';
                document.body.removeChild(ta);
            }
        }
        var attempt = navigator.clipboard && navigator.clipboard.writeText
            ? navigator.clipboard.writeText(text).catch(fallback)
            : new Promise(function (resolve) { fallback(); resolve(); });
        return attempt.then(function () {
            toast(okMessage || t('common.copied', 'Copied'), 'success');
            return true;
        }, function () {
            toast(t('muse.copy_failed', "Couldn't copy. Select the text and copy it."), 'error');
            return false;
        });
    }

    var state = {
        status: null,
        statusError: false,
        tools: null,
        toolsError: false,
        audit: null,
        auditError: false,
        auditKey: '',
        auditShown: AUDIT_PAGE,
        controlOnly: false,
        // {label, scope, host, stable} while the shown-once panel is open; never the token.
        created: null,
        // The first live read-only token's switch, for "Go to your tokens".
        firstReadSwitch: '',
        busy: {},
        gen: { status: 0, tools: 0, audit: 0 },
        timer: null
    };

    function busy() {
        for (var k in state.busy) if (state.busy.hasOwnProperty(k) && state.busy[k]) return true;
        return false;
    }

    function tokensOf(status) {
        return status && Array.isArray(status.tokens) ? status.tokens.filter(function (x) { return !!x && typeof x === 'object'; }) : [];
    }

    function maxTokens(status) {
        return positive(status && status.maxTokens) || 10;
    }

    function guideUrl(status) {
        var url = status && typeof status.guideUrl === 'string' ? status.guideUrl : '';
        return /^https:\/\//i.test(url) ? url : GUIDE_URL;
    }

    function lastUse(tokens) {
        var last = 0;
        tokens.forEach(function (tok) { last = Math.max(last, positive(tok.lastUsedSec)); });
        return last;
    }

    // ---- Hero and switches ----

    function renderHero() {
        var s = state.status;
        var title = $('museHeroTitle'), badge = $('museBadge');
        if (!title || !badge) return;
        if (!s) {
            title.textContent = state.statusError
                ? t('muse.hero_error', "Couldn't load Muse")
                : t('muse.hero_checking', 'Checking Muse…');
            badge.textContent = '—';
            badge.className = 'status-badge inactive r-hero-ctl';
            show('museStats', false);
            return;
        }
        var tokens = tokensOf(s);
        title.textContent = s.enabled
            ? t('muse.hero_on', 'Muse can connect')
            : t('muse.hero_off', 'Muse is switched off');
        badge.textContent = s.enabled ? t('status.on', 'ON') : t('status.off', 'OFF');
        badge.className = 'status-badge r-hero-ctl ' + (s.enabled ? 'active' : 'inactive');
        $('museStatTokens').textContent = t('muse.stat_tokens_value', '{n} of {max}', { n: tokens.length, max: maxTokens(s) });
        $('museStatControl').textContent = s.allowControl
            ? t('muse.stat_control_on', 'Allowed')
            : t('muse.stat_control_off', 'Off');
        var last = lastUse(tokens);
        $('museStatLast').textContent = last ? relTime(last, nowSec()) : t('muse.stat_last_never', 'Not yet');
        show('museStats', true);
    }

    function renderSwitches() {
        var s = state.status;
        var enabled = $('museEnabled'), control = $('museControl');
        if (!enabled || !control) return;
        if (s) {
            if (!state.busy.enabled) enabled.checked = !!s.enabled;
            if (!state.busy.control) control.checked = !!s.allowControl;
        }
        enabled.disabled = !s || !!state.busy.enabled;
        // With access off, control can still be turned off, never on.
        control.disabled = !s || !!state.busy.control || (!s.enabled && !s.allowControl);
        show('museControlOffHint', !!s && !s.enabled && !s.allowControl);
        show('museLockNote', !!s && !!s.lockOn);
        show('museStatusError', !s && state.statusError);
    }

    function setSwitch(which, on) {
        var input = $(which === 'enabled' ? 'museEnabled' : 'museControl');
        if (!state.status || state.busy[which]) return;
        state.busy[which] = true;
        state.gen.status++;
        renderSwitches();
        var payload = which === 'enabled' ? { enabled: on } : { allowControl: on };
        call('/api/mcp/settings', 'POST', payload).then(function (data) {
            state.busy[which] = false;
            if (typeof data.enabled === 'boolean') {
                applyStatus(data);
            } else {
                renderSwitches();
                refreshStatus();
            }
            var done = which === 'enabled'
                ? (on ? t('muse.enabled_on', 'Muse can connect') : t('muse.enabled_off', 'Muse is switched off'))
                : (on ? t('muse.control_on', 'Vehicle control allowed') : t('muse.control_off', 'Vehicle control off'));
            toast(done, 'success');
        }).catch(function (e) {
            state.busy[which] = false;
            input.checked = !on;
            renderSwitches();
            toast(errorText(e, t('muse.save_failed', "Couldn't save. Try again.")), 'error');
        });
    }

    // ---- Link ----

    function renderLink() {
        var s = state.status;
        if (!$('museLinkCard')) return;
        var ep = s && s.endpoint && typeof s.endpoint === 'object' ? s.endpoint : null;
        var host = hostOf(endpointUrl(ep));
        var stable = !!(ep && ep.stable === true);
        // No endpoint while only a link that changes (a quick tunnel) runs: say why instead of "no link".
        var moving = null;
        if (s && !host && Array.isArray(s.links)) {
            s.links.forEach(function (l) {
                if (!moving && l && typeof l === 'object' && hostOf(l.url) && l.stable !== true) moving = l;
            });
        }
        var movingNote = moving && typeof moving.note === 'string' ? moving.note : '';
        show('museLinkLoading', !s && !state.statusError);
        show('museLinkRow', !!host);
        show('museLinkNone', !!s && !host && !moving);
        show('museLinkUnstable', host ? !stable : !!moving);
        $('museLinkUnstableNote').textContent = movingNote;
        show('museLinkUnstableNote', !!movingNote);
        var kind = host ? linkName(ep.kind) : '';
        $('museEndpoint').textContent = mcpUrl(host);
        $('museLinkKind').textContent = kind;
        $('museLinkKind').hidden = !kind;
        var note = ep && typeof ep.note === 'string' ? ep.note : '';
        $('museLinkNote').textContent = note;
        show('museLinkNoteBox', !!host && !!note);
    }

    function openDaemons(e) {
        if (e && e.preventDefault) e.preventDefault();
        if (typeof window.AndroidBridge !== 'undefined' && typeof AndroidBridge.navigate === 'function') {
            try {
                if (AndroidBridge.navigate('daemons') === 'ok') return false;
            } catch (err) { /* the web page below */ }
        }
        window.location.href = 'daemons.html';
        return false;
    }

    function currentHost(endpoint) {
        return hostOf(endpointUrl(endpoint)) || hostOf(endpointUrl(state.status && state.status.endpoint));
    }

    function copyEndpoint() {
        copyText(mcpUrl(currentHost()), t('muse.endpoint_copied', 'Link copied'));
    }

    function copySetup() {
        var host = currentHost();
        if (!host) return;
        copyText(setupPrompt(host, guideUrl(state.status)), t('muse.setup_copied', 'Setup text copied'));
    }

    // ---- Tokens ----

    function tokenLabel(tok) {
        return plain(tok.label, 40) || t('muse.default_label', 'Muse');
    }

    function scopeChip(scope) {
        return scope === 'control'
            ? el('span', 'setting-badge', t('muse.scope_control_short', 'Read + control'))
            : el('span', 'setting-badge', t('muse.scope_read_short', 'Read-only'));
    }

    function tokenLines(tok, now) {
        var created = positive(tok.createdSec), expires = positive(tok.expiresSec), used = positive(tok.lastUsedSec);
        var parts = [];
        if (created) parts.push(t('muse.token_created', 'Created {date}', { date: day(created) }));
        if (!expires) parts.push(t('muse.token_never_expires', 'Never expires'));
        else if (expires <= now) parts.push(t('muse.token_expired', 'Expired'));
        else parts.push(t('muse.token_expires', 'Expires {date}', { date: day(expires) }));
        var use;
        if (used) {
            var via = linkName(tok.lastUsedLink);
            use = via
                ? t('muse.token_used_via', 'Last used {ago} via {link}', { ago: relTime(used, now), link: via })
                : t('muse.token_used', 'Last used {ago}', { ago: relTime(used, now) });
        } else {
            use = t('muse.token_unused', 'Not used yet');
        }
        return [parts.join(' · '), use];
    }

    function isLive(tok, now) {
        var expires = positive(tok.expiresSec);
        return !(expires && expires <= now);
    }

    // "Can control the car": ON is the control scope. While a change is on its way it shows the asked state.
    function scopeLine(tok, index) {
        var pending = state.busy['scope_' + tok.id];
        var id = 'museScopeSw' + index;
        var line = el('div', 'muse-scope-line');
        var text = el('label', 'muse-scope-text', t('muse.scope_switch', 'Can control the car'));
        text.setAttribute('for', id);
        var sw = el('label', 'toggle-switch');
        var input = el('input');
        input.type = 'checkbox';
        input.id = id;
        input.checked = pending ? pending === 'control' : tok.scope === 'control';
        input.disabled = !!pending;
        input.setAttribute('aria-label', t('muse.scope_switch_named', 'Can control the car: {label}', { label: tokenLabel(tok) }));
        input.addEventListener('change', function () { setScope(tok, input); });
        sw.appendChild(input);
        sw.appendChild(el('span', 'toggle-slider'));
        line.appendChild(text);
        line.appendChild(sw);
        if (!state.firstReadSwitch && !input.checked && !pending) state.firstReadSwitch = id;
        return line;
    }

    function updateTokenScope(id, info, scope) {
        if (!state.status) return;
        state.status.tokens = tokensOf(state.status).map(function (x) {
            if (x.id !== id) return x;
            if (info) return info;
            x.scope = scope;
            return x;
        });
    }

    // Raising to control may ask for Face ID / fingerprint (auth.js); a refusal or a failure puts the switch back.
    function setScope(tok, input) {
        var key = 'scope_' + tok.id;
        var want = input.checked ? 'control' : 'read';
        if (state.busy[key] || want === (tok.scope === 'control' ? 'control' : 'read')) {
            renderTokens();
            return;
        }
        state.busy[key] = want;
        state.gen.status++;
        renderTokens();
        call('/api/mcp/tokens/scope', 'POST', { id: tok.id, scope: want }).then(function (data) {
            delete state.busy[key];
            var info = data.info && typeof data.info === 'object' && data.info.id === tok.id ? data.info : null;
            var scope = info && (info.scope === 'control' || info.scope === 'read') ? info.scope : want;
            updateTokenScope(tok.id, info, scope);
            renderAll();
            var controlOn = !!(state.status && state.status.allowControl);
            toast(scope !== 'control' ? t('muse.scope_now_read', 'This token is now read-only.')
                : controlOn ? t('muse.scope_now_control', 'Muse can now use the controls — ask Muse to reconnect so it sees them.')
                : t('muse.scope_now_control_off', 'Vehicle control is off, so this token can only read until you allow it.'), 'success');
        }).catch(function (e) {
            delete state.busy[key];
            renderAll();
            toast(errorText(e, t('muse.scope_failed', "Couldn't change what this token may do.")), 'error');
            // 404: gone. 503: a read-only change can hold on the car although its save failed. Ask the car.
            if (e && (e.status === 404 || e.status === 503)) refreshStatus();
        });
    }

    // Control allowed, yet no live token may use it: Muse would still be read-only.
    function renderControlWarning() {
        var s = state.status, now = nowSec();
        var live = tokensOf(s).filter(function (tok) { return isLive(tok, now); });
        var some = live.some(function (tok) { return tok.scope === 'control'; });
        var warn = !!s && !!s.allowControl && !some;
        show('museNoControlToken', warn);
        show('museNoControlSome', warn && live.length > 0);
        show('museNoControlNone', warn && live.length === 0);
    }

    function goToTokens() {
        var none = !tokensOf(state.status).length;
        var title = $(none ? 'museScopeLabel' : 'museTokensListTitle');
        try {
            if (title && title.scrollIntoView) title.scrollIntoView({ block: 'center' });
        } catch (e) { /* older engines */ }
        var target = null;
        if (none) {
            var radios = document.getElementsByName('museScope');
            for (var i = 0; i < radios.length; i++) if (radios[i].value === 'control') target = radios[i];
        } else if (state.firstReadSwitch) {
            target = $(state.firstReadSwitch);
        }
        try {
            if (target) target.focus();
        } catch (e) { /* gone */ }
    }

    function renderTokens() {
        var list = $('museTokenList');
        if (!list) return;
        var s = state.status, now = nowSec();
        clear(list);
        var tokens = tokensOf(s);
        show('museTokensLoading', !s && !state.statusError);
        show('museTokensError', !s && state.statusError);
        show('museTokensEmpty', !!s && tokens.length === 0);
        show('museRevokeAllRow', tokens.length > 0);
        var full = !!s && tokens.length >= maxTokens(s);
        show('museTokensFull', full);
        if ($('museTokensFull')) {
            $('museTokensFull').textContent = t('muse.tokens_full',
                "You have the most tokens allowed ({max}). Revoke one to create another.", { max: maxTokens(s) });
        }
        $('museCreateBtn').disabled = !s || full || !!state.busy.create;
        $('museRevokeAllBtn').disabled = !!state.busy.revokeAll;
        state.firstReadSwitch = '';
        tokens.forEach(function (tok, index) {
            var row = el('div', 'setting-row muse-token-row');
            var info = el('div', 'setting-info');
            var name = el('div', 'setting-name');
            name.appendChild(el('span', 'muse-token-label', tokenLabel(tok)));
            name.appendChild(scopeChip(tok.scope));
            var expires = positive(tok.expiresSec);
            if (expires && expires <= now) name.appendChild(el('span', 'status-badge errored', t('muse.token_expired', 'Expired')));
            info.appendChild(name);
            var lines = tokenLines(tok, now);
            info.appendChild(el('div', 'setting-desc', lines[0]));
            info.appendChild(el('div', 'setting-desc', lines[1]));
            if (isLive(tok, now)) info.appendChild(scopeLine(tok, index));
            row.appendChild(info);
            var control = el('div', 'setting-control');
            var button = el('button', 'btn btn-danger-ghost', t('muse.revoke', 'Revoke'));
            button.type = 'button';
            button.setAttribute('aria-label', t('muse.revoke_named', 'Revoke {label}', { label: tokenLabel(tok) }));
            button.addEventListener('click', function () { revoke(tok, button); });
            control.appendChild(button);
            row.appendChild(control);
            list.appendChild(row);
        });
    }

    function selectedScope() {
        var radios = document.getElementsByName('museScope');
        for (var i = 0; i < radios.length; i++) if (radios[i].checked) return radios[i].value === 'control' ? 'control' : 'read';
        return 'read';
    }

    function create() {
        if (state.busy.create || !state.status) return;
        // An empty name stays empty on the car; the page shows the default name in the page's language.
        var typed = plain($('museLabel').value, 40);
        var label = typed || t('muse.default_label', 'Muse');
        var days = parseInt($('museExpiry').value, 10);
        if ([0, 7, 30, 90, 365].indexOf(days) < 0) days = 90;
        var scope = selectedScope();
        state.busy.create = true;
        renderTokens();
        call('/api/mcp/tokens', 'POST', { label: typed, scope: scope, expiresInDays: days }).then(function (data) {
            if (typeof data.token !== 'string' || !data.token) throw new Error('no token');
            state.busy.create = false;
            $('museLabel').value = '';
            showCreated(data, label, scope);
            if (data.info && state.status) state.status.tokens = tokensOf(state.status).concat([data.info]);
            renderAll();
            refreshStatus();
        }).catch(function (e) {
            state.busy.create = false;
            renderTokens();
            var fallback = e && e.status === 409
                ? t('muse.tokens_full', "You have the most tokens allowed ({max}). Revoke one to create another.",
                    { max: maxTokens(state.status) })
                : t('muse.create_failed', "Couldn't create the token.");
            toast(e && e.status === 409 ? fallback : errorText(e, fallback), 'error');
        });
    }

    function drawQr(box, text) {
        clear(box);
        var qr = text ? qrEncode(text, 'M') : null;
        if (!qr) return false;
        var NS = 'http://www.w3.org/2000/svg', n = qr.size + 8;
        var svg = document.createElementNS(NS, 'svg');
        svg.setAttribute('viewBox', '0 0 ' + n + ' ' + n);
        svg.setAttribute('role', 'img');
        svg.setAttribute('aria-label', t('muse.qr_label', 'QR code of the token'));
        svg.setAttribute('shape-rendering', 'crispEdges');
        var bg = document.createElementNS(NS, 'rect');
        bg.setAttribute('width', String(n));
        bg.setAttribute('height', String(n));
        bg.setAttribute('fill', '#fff');
        var path = document.createElementNS(NS, 'path');
        path.setAttribute('d', qrPath(qr, 4));
        path.setAttribute('fill', '#000');
        svg.appendChild(bg);
        svg.appendChild(path);
        box.appendChild(svg);
        return true;
    }

    // The panel's words, without the token: re-run when the status or the language changes.
    function renderCreated() {
        var c = state.created, box = $('museCreated');
        if (!c || !box || box.hidden) return;
        var s = state.status || {};
        var host = c.host || currentHost();
        var stable = c.host && c.stable !== null ? c.stable : !!(s.endpoint && s.endpoint.stable === true);
        $('museCreatedTitle').textContent = t('muse.created_title', 'Token for {label}', { label: c.label });
        $('musePrompt').textContent = host ? setupPrompt(host, guideUrl(s)) : '';
        show('musePromptBox', !!host);
        show('musePromptNoLink', !host);
        show('museCreatedUnstable', !!host && !stable);
        show('museCreatedOff', !s.enabled);
        show('museCreatedReadOnly', c.scope === 'control' && !s.allowControl);
        var svg = $('museQr').firstChild;
        if (svg && svg.setAttribute) svg.setAttribute('aria-label', t('muse.qr_label', 'QR code of the token'));
    }

    function showCreated(data, label, scope) {
        var ep = data.endpoint && typeof data.endpoint === 'object' ? data.endpoint : null;
        state.created = { label: label, scope: scope, host: hostOf(endpointUrl(data.endpoint)),
            stable: ep && typeof ep.stable === 'boolean' ? ep.stable : null };
        $('museToken').textContent = data.token;
        show('museQrBox', drawQr($('museQr'), data.token));
        show('museCreated', true);
        renderCreated();
        var heading = $('museCreatedTitle');
        try {
            heading.focus();
            if (heading.scrollIntoView) heading.scrollIntoView({ block: 'center' });
        } catch (e) { /* older engines */ }
    }

    function hideCreated(keepFocus) {
        var token = $('museToken');
        if (!token) return;
        state.created = null;
        token.textContent = '';
        clear($('museQr'));
        $('musePrompt').textContent = '';
        show('museCreated', false);
        if (!keepFocus && $('museLabel')) {
            try { $('museLabel').focus(); } catch (e) { /* gone */ }
        }
    }

    function copyToken() {
        copyText($('museToken').textContent, t('muse.token_copied', 'Token copied'));
    }

    function copyCreatedSetup() {
        copyText($('musePrompt').textContent, t('muse.setup_copied', 'Setup text copied'));
    }

    function confirmed(opts) {
        if (BYD.utils && typeof BYD.utils.confirmDialog === 'function') return BYD.utils.confirmDialog(opts);
        return Promise.resolve(window.confirm(opts.body ? opts.title + '\n\n' + opts.body : opts.title));
    }

    function dropToken(id) {
        if (state.status) state.status.tokens = tokensOf(state.status).filter(function (x) { return x.id !== id; });
        renderAll();
    }

    function revoke(tok, button) {
        var label = tokenLabel(tok);
        confirmed({
            title: t('muse.revoke_confirm_title', 'Revoke {label}?', { label: label }),
            body: t('muse.revoke_confirm_body', 'Muse can no longer use this token. This can\'t be undone.'),
            confirmLabel: t('muse.revoke', 'Revoke'),
            danger: true
        }).then(function (ok) {
            if (!ok) return;
            button.disabled = true;
            state.busy.revoke = true;
            state.gen.status++;
            call('/api/mcp/tokens/revoke', 'POST', { id: tok.id }).then(function () {
                state.busy.revoke = false;
                dropToken(tok.id);
                toast(t('muse.revoked', 'Token revoked'), 'success');
                refreshStatus();
                try { $('museLabel').focus(); } catch (e) { /* gone */ }
            }).catch(function (e) {
                state.busy.revoke = false;
                if (e && e.status === 404) {
                    // Revoked elsewhere or expired: the row goes now, the list is read again below.
                    dropToken(tok.id);
                    toast(t('muse.revoke_gone', 'That token was already revoked.'), 'info');
                } else {
                    button.disabled = false;
                    toast(errorText(e, t('muse.revoke_failed', "Couldn't revoke the token.")), 'error');
                }
                refreshStatus();
            });
        });
    }

    function revokeAll() {
        if (state.busy.revokeAll || !tokensOf(state.status).length) return;
        confirmed({
            title: t('muse.revoke_all_confirm_title', 'Revoke every Muse token?'),
            body: t('muse.revoke_all_confirm_body', 'Muse is signed out of this car until you create a new token.'),
            confirmLabel: t('muse.revoke_all', 'Revoke all'),
            danger: true
        }).then(function (ok) {
            if (!ok) return;
            state.busy.revokeAll = true;
            state.gen.status++;
            renderTokens();
            call('/api/mcp/tokens/revoke-all', 'POST', {}).then(function () {
                state.busy.revokeAll = false;
                if (state.status) state.status.tokens = [];
                renderAll();
                toast(t('muse.revoked_all', 'All Muse tokens revoked'), 'success');
                refreshStatus();
            }).catch(function (e) {
                state.busy.revokeAll = false;
                renderTokens();
                toast(errorText(e, t('muse.revoke_failed', "Couldn't revoke the token.")), 'error');
                refreshStatus();
            });
        });
    }

    // ---- What Muse can do ----

    function toolRow(tool) {
        var item = el('li', 'muse-tool');
        item.appendChild(el('span', 'muse-tool-name', toolTitle(tool.name, state.tools)));
        var blurb = t('muse.tool_desc.' + tool.name, '');
        if (blurb) item.appendChild(el('span', 'muse-tool-desc', blurb));
        return item;
    }

    function renderTools() {
        var read = $('museToolsRead'), control = $('museToolsControl');
        if (!read || !control) return;
        clear(read);
        clear(control);
        var tools = state.tools;
        show('museToolsLoading', !tools && !state.toolsError);
        show('museToolsError', !tools && state.toolsError);
        show('museToolsLists', !!tools);
        var s = state.status;
        var controlOn = !!(s && s.enabled && s.allowControl);
        $('museToolsControlGroup').className = 'muse-tool-group' + (controlOn ? '' : ' is-off');
        show('museToolsControlHint', !!s && !controlOn);
        show('museToolsOffHint', !!s && !s.enabled);
        (tools || []).forEach(function (tool) {
            if (!tool || typeof tool.name !== 'string') return;
            (tool.scope === 'control' ? control : read).appendChild(toolRow(tool));
        });
        var limits = s && s.limits;
        show('museLimits', !!limits);
        if (limits) {
            $('museLimits').textContent = t('muse.limits',
                'Limits: {read} reads, {control} controls and {camera} camera stills a minute.', {
                    read: positive(limits.readPerMin) || 60,
                    control: positive(limits.controlPerMin) || 12,
                    camera: positive(limits.cameraPerMin) || 6
                });
        }
    }

    // ---- Activity ----

    // Every field of an entry can carry agent text (the client's own name, a made-up tool): text nodes only.
    function auditRow(entry, now) {
        var row = el('div', 'muse-log-row');
        var head = el('div', 'muse-log-head');
        head.appendChild(el('span', 'muse-log-title', actionTitle(entry, state.tools)));
        var chip = outcome(entry);
        head.appendChild(el('span', 'status-badge ' + chip.cls, chip.label));
        row.appendChild(head);
        var summary = plain(entry.s, 200);
        if (summary) row.appendChild(el('div', 'muse-log-summary', summary));
        // Relative within a day, then the date; the exact time is the tooltip.
        var sec = entrySec(entry), meta = [];
        if (sec) meta.push(now - sec < 86400 ? relTime(sec, now) : when(sec));
        var label = plain(entry.label, 60) || (entry.id ? t('muse.default_label', 'Muse') : '');
        if (label) meta.push(label);
        var via = linkName(entry.link);
        if (via) meta.push(via);
        var metaLine = el('div', 'muse-log-meta', meta.join(' · '));
        if (sec) metaLine.title = when(sec);
        row.appendChild(metaLine);
        return row;
    }

    function renderAudit() {
        var list = $('museAuditList');
        if (!list) return;
        clear(list);
        $('museAuditFilter').checked = state.controlOnly;
        $('museAuditFilterChip').classList.toggle('active', state.controlOnly);
        $('museAuditClear').disabled = !state.audit || !state.audit.length || !!state.busy.clear;
        var entries = state.audit ? filterAudit(state.audit, state.controlOnly, state.tools) : [];
        show('museAuditLoading', !state.audit && !state.auditError);
        show('museAuditError', !state.audit && state.auditError);
        show('museAuditEmpty', !!state.audit && entries.length === 0);
        $('museAuditEmpty').textContent = state.controlOnly && state.audit && state.audit.length
            ? t('muse.audit_empty_control', 'No vehicle controls yet.')
            : t('muse.audit_empty', 'Nothing yet. Muse\'s calls to this car show here.');
        var now = nowSec();
        entries.slice(0, state.auditShown).forEach(function (entry) { list.appendChild(auditRow(entry, now)); });
        show('museAuditMore', entries.length > state.auditShown);
    }

    function toggleControlOnly() {
        state.controlOnly = !!$('museAuditFilter').checked;
        state.auditShown = AUDIT_PAGE;
        renderAudit();
    }

    function showMore() {
        state.auditShown += AUDIT_PAGE;
        renderAudit();
    }

    function clearAudit() {
        if (state.busy.clear || !state.audit || !state.audit.length) return;
        confirmed({
            title: t('muse.audit_clear_confirm_title', 'Clear Muse activity?'),
            body: t('muse.audit_clear_confirm_body', 'This removes the list of Muse\'s calls from the car.'),
            confirmLabel: t('common.clear', 'Clear'),
            danger: true
        }).then(function (ok) {
            if (!ok) return;
            state.busy.clear = true;
            state.gen.audit++;
            renderAudit();
            call('/api/mcp/audit/clear', 'POST', {}).then(function () {
                state.busy.clear = false;
                state.audit = [];
                state.auditKey = '';
                renderAudit();
                toast(t('muse.audit_cleared', 'Activity cleared'), 'success');
            }).catch(function (e) {
                state.busy.clear = false;
                renderAudit();
                toast(errorText(e, t('muse.audit_clear_failed', "Couldn't clear the activity.")), 'error');
            });
        });
    }

    // ---- Loading ----

    function renderAll() {
        renderHero();
        renderSwitches();
        renderLink();
        renderTokens();
        renderControlWarning();
        renderCreated();
        renderTools();
        renderAudit();
        var guide = $('museGuideLink');
        if (guide) guide.href = guideUrl(state.status);
    }

    function applyStatus(data) {
        state.status = data;
        state.statusError = false;
        renderAll();
    }

    function refreshStatus() {
        var gen = ++state.gen.status;
        return call('/api/mcp/status', 'GET').then(function (data) {
            if (gen === state.gen.status) applyStatus(data);
        }).catch(function () {
            if (gen !== state.gen.status) return;
            // A failed refresh keeps what the page already shows.
            if (!state.status) {
                state.statusError = true;
                renderAll();
            }
        });
    }

    function refreshTools() {
        var gen = ++state.gen.tools;
        return call('/api/mcp/tools', 'GET').then(function (data) {
            if (gen !== state.gen.tools) return;
            state.tools = Array.isArray(data.tools) ? data.tools : [];
            state.toolsError = false;
            renderTools();
            renderAudit();
        }).catch(function () {
            if (gen !== state.gen.tools || state.tools) return;
            state.toolsError = true;
            renderTools();
        });
    }

    function refreshAudit() {
        var gen = ++state.gen.audit;
        return call('/api/mcp/audit?limit=' + AUDIT_LIMIT, 'GET').then(function (data) {
            if (gen !== state.gen.audit) return;
            var entries = Array.isArray(data.entries) ? data.entries : [];
            var key = JSON.stringify(entries);
            state.auditError = false;
            if (state.audit && key === state.auditKey) return;
            state.audit = entries;
            state.auditKey = key;
            renderAudit();
        }).catch(function () {
            if (gen !== state.gen.audit || state.audit) return;
            state.auditError = true;
            renderAudit();
        });
    }

    function refreshActivity() {
        refreshAudit();
        if (!busy()) refreshStatus();
    }

    function tick() {
        if (document.hidden || busy()) return;
        refreshStatus();
        refreshAudit();
    }

    function on(id, type, handler) {
        var node = $(id);
        if (node) node.addEventListener(type, handler);
    }

    function init() {
        on('museEnabled', 'change', function () { setSwitch('enabled', $('museEnabled').checked); });
        on('museControl', 'change', function () { setSwitch('control', $('museControl').checked); });
        on('museStatusRetry', 'click', function () { refreshStatus(); refreshTools(); refreshAudit(); });
        on('museEndpointCopy', 'click', copyEndpoint);
        on('museSetupCopy', 'click', copySetup);
        on('museDaemonsLink', 'click', openDaemons);
        on('museDaemonsLink2', 'click', openDaemons);
        on('museCreateBtn', 'click', create);
        on('museLabel', 'keydown', function (e) {
            if (e.key === 'Enter' || e.keyCode === 13) {
                e.preventDefault();
                create();
            }
        });
        on('museTokenCopy', 'click', copyToken);
        on('musePromptCopy', 'click', copyCreatedSetup);
        on('museDoneBtn', 'click', function () { hideCreated(false); });
        on('museRevokeAllBtn', 'click', revokeAll);
        on('museNoControlLink', 'click', goToTokens);
        on('museToolsRetry', 'click', refreshTools);
        on('museAuditFilter', 'change', toggleControlOnly);
        on('museAuditRefresh', 'click', refreshActivity);
        on('museAuditRetry', 'click', refreshAudit);
        on('museAuditClear', 'click', clearAudit);
        on('museAuditMore', 'click', showMore);
        // The token leaves the page with it, the back/forward cache included.
        window.addEventListener('pagehide', function () { hideCreated(true); });
        document.addEventListener('visibilitychange', function () { if (!document.hidden) tick(); });
        if (BYD.i18n && typeof BYD.i18n.onChange === 'function') BYD.i18n.onChange(renderAll);
        renderAll();
        refreshStatus();
        refreshTools();
        refreshAudit();
        if (!state.timer) state.timer = setInterval(tick, REFRESH_MS);
    }

    // ---- Muse card on the Sessions page ----

    var summaryGen = 0;
    function summaryText(status) {
        if (!status.enabled) return t('muse.summary_off', 'Off');
        var n = tokensOf(status).length;
        if (n === 0) return t('muse.summary_on_none', 'On · no tokens');
        if (n === 1) return t('muse.summary_on_one', 'On · 1 token');
        return t('muse.summary_on_many', 'On · {n} tokens', { n: n });
    }

    function refreshSummary() {
        var line = $('museSummary');
        if (!line) return Promise.resolve();
        var gen = ++summaryGen;
        return call('/api/mcp/status', 'GET').then(function (data) {
            if (gen === summaryGen) line.textContent = summaryText(data);
        }).catch(function () {
            if (gen === summaryGen) line.textContent = t('muse.summary_failed', "Couldn't load the Muse status.");
        });
    }

    BYD.muse = {
        init: init,
        refreshSummary: refreshSummary,
        openDaemons: openDaemons,
        // Pure parts, for the harness.
        _hostOf: hostOf,
        _mcpUrl: mcpUrl,
        _setupPrompt: setupPrompt,
        _relTime: relTime,
        _entrySec: entrySec,
        _plain: plain,
        _outcome: outcome,
        _filterAudit: filterAudit,
        _actionTitle: actionTitle,
        _summaryText: summaryText,
        _qrEncode: qrEncode,
        _qrPath: qrPath,
        _state: state
    };
})();
