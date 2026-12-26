// ES5-only — read-only SafeKeep summary for the web dashboard.
(function (window) {
    'use strict';

    var timer = null, request = null, snapshot = null;
    var enabled = null, initialized = false, lastTransfers = null;

    var t = window.SafeKeepCommon.t;
    var fmtBytes = window.SafeKeepCommon.fmtBytes;
    var statusReason = window.SafeKeepCommon.statusReason;

    function el(id) { return document.getElementById('dashSafeKeep' + id); }

    function setText(node, value) {
        if (node.textContent !== value) node.textContent = value;
    }

    function number(value) {
        return typeof value === 'number' && isFinite(value) && value > 0 ? value : 0;
    }

    function render() {
        var card = el('');
        card.hidden = !enabled;
        if (!enabled) return;
        var s = snapshot;
        var label = '', reason = '', queue = '', dot = 'dot-idle', transfers = [];
        if (!s) {
            label = t('safekeep.load_failed', 'Could not load SafeKeep');
            dot = 'dot-warn';
        } else if (!s.destinations.length) {
            label = t('safekeep.badge_on', 'ON');
            reason = t('safekeep.setup_empty', 'Connect your first storage to start backing up.');
        } else {
            var count = 0, bytes = 0, failed = 0;
            Object.keys(s.backlog || {}).forEach(function (lane) {
                var b = s.backlog[lane] || {};
                count += number(b.count);
                bytes += number(b.bytes);
                failed += number(b.failed);
            });
            var badDest = s.destinations.filter(function (d) {
                return d && (d.state === 'needs_auth' || d.state === 'quota_full' || d.state === 'auth_retry');
            })[0];
            if (failed || badDest) {
                label = t('safekeep.badge_attention', 'CHECK');
                dot = 'dot-warn';
            } else if (s.state === 'uploading') {
                label = t('safekeep.st_uploading', 'Uploading');
                dot = 'dot-active';
            } else if (s.state === 'paused') {
                label = t('safekeep.st_paused', 'Paused');
            } else if (s.state === 'waiting' || count) {
                label = t('safekeep.st_waiting', 'Waiting');
                dot = 'dot-warn';
            } else {
                label = t('safekeep.st_idle', 'Up to date');
                dot = 'dot-good';
            }
            reason = statusReason(s, badDest ? badDest.state : s.reason, badDest);
            queue = t('safekeep.queue_title', 'Queue') + ': ' + BYD.units.num(count, 0);
            if (count) queue += ' · ' + t('safekeep.to_upload', '{size} to upload', { size: fmtBytes(bytes) });
            if (failed) queue += ' · ' + t('safekeep.n_failed', '{n} failed', { n: BYD.units.num(failed, 0) });
            transfers = (Array.isArray(s.current) ? s.current : []).filter(function (c) {
                return c && typeof c.name === 'string';
            }).map(function (c) {
                var sent = number(c.sent), size = number(c.size), speed = number(c.kbps);
                var dest = s.destinations.filter(function (d) { return d && d.id === c.dest; })[0];
                var name = c.name + (dest && dest.name ? ' → ' + dest.name : '');
                var meta = fmtBytes(sent) + (size ? ' / ' + fmtBytes(size) : '');
                if (speed) meta += ' · ' + (speed >= 1000
                    ? t('safekeep.speed_mbps', '{n} Mbps', { n: BYD.units.num(speed / 1000, 1) })
                    : t('safekeep.speed_kbps', '{n} kbps', { n: BYD.units.num(speed, 0) }));
                var pct = size ? Math.min(100, Math.round(sent * 100 / size)) : null;
                if (pct !== null) meta += ' · ' + BYD.units.num(pct, 0) + '%';
                return { name: name, meta: meta, pct: pct };
            });
        }
        setText(el('State'), label);
        el('Dot').className = 'ic_status_dot ' + dot;
        setText(el('Reason'), reason);
        setText(el('Queue'), queue);
        var signature = JSON.stringify(transfers);
        if (signature === lastTransfers) return;
        lastTransfers = signature;
        var list = el('Transfers');
        list.textContent = '';
        transfers.forEach(function (c) {
            var row = document.createElement('div');
            row.className = 'dash-safekeep-transfer';
            var name = document.createElement('div');
            name.textContent = c.name;
            var meta = document.createElement('div');
            meta.className = 'dash-safekeep-summary';
            meta.textContent = c.meta;
            row.appendChild(name);
            row.appendChild(meta);
            if (c.pct !== null) {
                var bar = document.createElement('div');
                bar.className = 'dash-mini-bar';
                bar.setAttribute('role', 'progressbar');
                bar.setAttribute('aria-label', c.name);
                bar.setAttribute('aria-valuemin', '0');
                bar.setAttribute('aria-valuemax', '100');
                bar.setAttribute('aria-valuenow', String(c.pct));
                var fill = document.createElement('i');
                fill.style.width = c.pct + '%';
                bar.appendChild(fill);
                row.appendChild(bar);
            }
            list.appendChild(row);
        });
    }

    function stopTimer() {
        if (timer !== null) window.clearTimeout(timer);
        timer = null;
    }

    function schedule() {
        stopTimer();
        if (document.hidden || enabled === false) return;
        // Match the dedicated page's fast cadence only during active transfers.
        var delay = !snapshot ? 60000 : snapshot.state === 'uploading' ? 3000 : 15000;
        timer = window.setTimeout(refresh, delay);
    }

    function refresh() {
        if (document.hidden || request) return request;
        stopTimer();
        var options = { method: 'GET', cache: 'no-store' };
        var abort = typeof window.AbortController === 'function' ? new window.AbortController() : null;
        if (abort) options.signal = abort.signal;
        var timeout;
        var deadline = new Promise(function (resolve, reject) {
            timeout = window.setTimeout(function () {
                reject(new Error('SafeKeep status timed out'));
                if (abort) abort.abort();
            }, 15000);
        });
        var response = Promise.resolve().then(function () {
            return window.fetch('/api/safekeep/status', options);
        }).then(function (r) {
            if (!r.ok) throw new Error('SafeKeep status unavailable');
            return r.json();
        });
        request = Promise.race([response, deadline]).then(function (s) {
            if (!s || typeof s.enabled !== 'boolean' || !Array.isArray(s.destinations)
                    || (s.enabled && ['uploading', 'paused', 'waiting', 'idle'].indexOf(s.state) < 0)) {
                throw new Error('Invalid SafeKeep status');
            }
            enabled = s.enabled;
            snapshot = s;
            render();
        }).catch(function () {
            // Never present stale progress or treat an unavailable daemon as disabled.
            snapshot = null;
            render();
        }).then(function () {
            window.clearTimeout(timeout);
            request = null;
            schedule();
        });
        return request;
    }

    function init() {
        if (initialized || !el('')) return;
        initialized = true;
        BYD.i18n.onChange(render);
        document.addEventListener('visibilitychange', function () {
            if (document.hidden) stopTimer();
            else refresh();
        });
        // Some background-opened tabs do not dispatch visibilitychange on first focus.
        window.addEventListener('pageshow', refresh);
        window.addEventListener('focus', refresh);
        refresh();
    }

    window.BYD.safeKeepDashboard = { init: init, refresh: refresh };
}(window));
