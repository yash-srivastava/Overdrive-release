// ES5-only — Chrome 58 / Android 7.1 head-unit floor.
// SafeKeep status badge on each Recordings card (saved / uploading / queued / waiting / failed),
// with a tap sheet for Upload now, Lock and Open in cloud. Silent when SafeKeep is off.
window.SafeKeepBadges = (function () {
    'use strict';

    var enabled = null;
    var statusPromise = null;
    var metered = false;
    var states = {};
    var pending = null;
    var refreshTimer = null;
    var statesGeneration = 0;

    function t(key, fallback, vars) {
        var s = null;
        try { s = (window.BYD && BYD.i18n) ? BYD.i18n.t(key, vars) : null; } catch (e) { s = null; }
        if (!s || s === key) {
            s = fallback;
            if (vars) for (var k in vars) if (vars.hasOwnProperty(k)) s = s.split('{' + k + '}').join(String(vars[k]));
        }
        return s;
    }

    function esc(s) {
        return String(s == null ? '' : s).replace(/&/g, '&amp;').replace(/</g, '&lt;')
            .replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;');
    }

    function post(url, body) {
        return fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body || {}) })
            .then(function (r) {
                return r.json().then(function (j) {
                    if (!j || typeof j !== 'object') j = {};
                    j.httpStatus = r.status;
                    if (!r.ok && j.success === true) j.success = false;
                    return j;
                }, function () {
                    return { success: false, httpStatus: r.status };
                });
            })
            .catch(function () {
                // Keep callers on their normal failure path when the daemon is
                // temporarily unreachable; do not leave action sheets hanging.
                return { success: false, httpStatus: 0, message: t('errors.network', 'Network error') };
            });
    }

    function checkEnabled() {
        if (enabled !== null) return Promise.resolve(enabled);
        if (statusPromise) return statusPromise;

        statusPromise = fetch('/api/safekeep/status').then(function (r) {
            if (!r.ok) throw new Error('SafeKeep status HTTP ' + r.status);
            return r.json();
        }).then(function (s) {
            if (!s || typeof s.enabled !== 'boolean') {
                throw new Error('Invalid SafeKeep status response');
            }
            enabled = !!(s.enabled && s.destinations && s.destinations.length);
            metered = !!(s.network && s.network.metered);
            return enabled;
        }).catch(function () {
            // A transient error must not be cached as "SafeKeep disabled".
            // The next recordings render can retry the status request.
            return false;
        }).then(function (result) {
            statusPromise = null;
            return result;
        });

        return statusPromise;
    }

    /** Called after every Recordings render; coalesced so re-renders don't fan out requests. */
    function decorate() {
        if (pending) return;
        pending = setTimeout(function () {
            pending = null;
            checkEnabled().then(function (on) {
                showQueueButton(on);
                if (on) fetchStates();
            });
        }, 250);
    }

    function showQueueButton(on) {
        var button = document.getElementById('selectSafeKeepBtn');
        if (button) button.style.display = on ? '' : 'none';
    }

    function badgeEls() {
        return document.querySelectorAll('.sk-badge[data-sk-file]');
    }

    // Events mode: an event's badge also names its dashcam front videos (data-sk-partners, '/'-separated).
    function filesOf(el) {
        var f = el.getAttribute('data-sk-file');
        var out = f ? [f] : [];
        var more = (el.getAttribute('data-sk-partners') || '').split('/');
        for (var i = 0; i < more.length; i++) if (more[i] && out.indexOf(more[i]) < 0) out.push(more[i]);
        return out;
    }

    // One state for an event: the least advanced video wins, the progress counts every video's bytes,
    // and it is locked only when every video is (partly when some are). A video outside the SafeKeep
    // rules (none) does not hold the others back: the event reads "Not saved" only when all are.
    var ORDER = ['failed', 'uploading', 'queued', 'waiting', 'saved'];
    function combined(files, sizes) {
        var main = states[files[0]];
        if (!main || files.length < 2) return main;
        var worst = null, locked = 0, known = 0, total = 0, sent = 0;
        for (var i = 0; i < files.length; i++) {
            var st = states[files[i]];
            if (!st) continue;
            known++;
            if (st.locked) locked++;
            if (ORDER.indexOf(st.state) < 0) continue;
            if (!worst || ORDER.indexOf(st.state) < ORDER.indexOf(worst.state)) worst = st;
            var w = sizes[i] > 0 ? sizes[i] : 1;
            total += w;
            sent += w * (st.state === 'saved' ? 100 : st.state === 'uploading' ? (st.progress || 0) : 0);
        }
        worst = worst || main;
        return { state: worst.state, reason: worst.reason, errorClass: worst.errorClass, link: main.link,
            progress: total ? Math.floor(sent / total) : 0, locked: locked === known, partly: locked > 0 && locked < known,
            own: worst };
    }

    function sizesOf(el) {
        var raw = (el.getAttribute('data-sk-sizes') || '').split('/'), out = [];
        for (var i = 0; i < raw.length; i++) out.push(parseFloat(raw[i]) || 0);
        return out;
    }

    // The kept video of a partly locked event.
    function partlyText(files) {
        return states[files[0]] && states[files[0]].locked
            ? t('safekeep.partly_360', 'Partly locked · only the 360° video is kept')
            : t('safekeep.partly_front', 'Partly locked · only the windshield video is kept');
    }

    function fetchStates() {
        if (enabled === false) return;
        var generation = ++statesGeneration;
        var els = badgeEls();
        var files = [];
        for (var i = 0; i < els.length && files.length < 200; i++) {
            var own = filesOf(els[i]);
            for (var j = 0; j < own.length && files.length < 200; j++) if (files.indexOf(own[j]) < 0) files.push(own[j]);
        }
        if (!files.length) {
            scheduleRefresh();
            return;
        }
        post('/api/safekeep/clips', { files: files }).then(function (r) {
            // A newer recordings render or refresh owns the badge state.
            if (generation !== statesGeneration) return;
            if (r.httpStatus === 409) {
                enabled = false;
                if (refreshTimer !== null) clearTimeout(refreshTimer);
                refreshTimer = null;
                hideAll();
                showQueueButton(false);
                return;
            }
            if (!r.success) {
                // Keep the last known busy badges polling after transient failures.
                if (r.httpStatus === 0 || r.httpStatus === 408 ||
                    r.httpStatus >= 500 || (r.httpStatus >= 200 && r.httpStatus < 300)) {
                    scheduleRefresh();
                } else {
                    if (refreshTimer !== null) clearTimeout(refreshTimer);
                    refreshTimer = null;
                }
                return;
            }
            states = r.states || {};
            render();
            scheduleRefresh();
        });
    }

    function scheduleRefresh() {
        if (refreshTimer !== null) clearTimeout(refreshTimer);
        refreshTimer = null;
        if (enabled === false || document.hidden) return;
        // Only clips still present in the recordings list should drive polling.
        var els = badgeEls();
        for (var i = 0; i < els.length && refreshTimer === null; i++) {
            var own = filesOf(els[i]);
            for (var j = 0; j < own.length; j++) {
                var st = states[own[j]];
                if (st && (st.state === 'uploading' || st.state === 'queued')) {
                    refreshTimer = setTimeout(fetchStates, 4000);
                    break;
                }
            }
        }
    }

    function hideAll() {
        var els = badgeEls();
        for (var i = 0; i < els.length; i++) els[i].setAttribute('hidden', '');
    }

    var LOCK_ICON = '<svg class="r-inline-ico" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="4" y="11" width="16" height="10" rx="2"/><path d="M8 11V7a4 4 0 0 1 8 0v4"/></svg>';

    function label(st) {
        var lock = '';
        switch (st.state) {
            case 'saved': return lock + '✓ ' + t('safekeep.b_saved', 'Saved');
            case 'uploading': return lock + '↑ ' + (st.progress || 0) + '%';
            case 'queued': return lock + t('safekeep.b_queued', 'Queued');
            case 'waiting': return lock + t('safekeep.b_waiting', 'Waiting');
            case 'failed': return lock + '! ' + t('safekeep.b_failed', 'Failed');
            default: return lock + t('safekeep.b_none', 'Not saved');
        }
    }

    function render() {
        var els = badgeEls();
        for (var i = 0; i < els.length; i++) {
            var el = els[i];
            var files = filesOf(el);
            var st = combined(files, files.length > 1 ? sizesOf(el) : []);
            if (!st) { el.setAttribute('hidden', ''); continue; }
            // Partly locked shows in warning tones, whatever the uploads are doing.
            el.className = 'sk-badge sk-' + (st.partly ? 'queued' : st.state === 'uploading' ? 'up' : st.state);
            el.textContent = st.partly ? t('safekeep.badge_partly', 'Partly locked') : label(st);
            if (st.locked || st.partly) el.insertAdjacentHTML('afterbegin', LOCK_ICON);
            el.title = st.partly ? partlyText(files) : st.state === 'failed' ? failedText(st) : reasonText(st.reason);
            el.removeAttribute('hidden');
            el.onclick = (function (files, st) {
                return function (e) {
                    // In select mode the tap belongs to the card (toggle selection), not the sheet.
                    if (window.BYD && BYD.events && BYD.events.selectMode) return;
                    if (e) { e.stopPropagation(); e.preventDefault(); }
                    openSheet(files, st);
                };
            })(files, st);
        }
    }

    // Same codes as reasonText() in safekeep.js (engine guards and retry error classes).
    function reasonText(code) {
        var m = {
            waiting_wifi: t('safekeep.r_waiting_wifi', 'Waiting for Wi-Fi'),
            waiting_home_wifi: t('safekeep.r_waiting_home_wifi', 'Waiting for home Wi-Fi'),
            waiting_parked: t('safekeep.r_waiting_parked', 'Waiting until the car is parked'),
            waiting_charging: t('safekeep.r_waiting_charging', 'Waiting for charging'),
            outside_window: t('safekeep.r_outside_window', 'Outside the upload time window'),
            manual_only: t('safekeep.r_manual_only', 'Uploads only when you ask'),
            mobile_cap: t('safekeep.r_mobile_cap', 'Monthly mobile data allowance used'),
            mobile_repair: t('safekeep.r_mobile_repair', 'Mobile data waits for Wi-Fi: the upload record was repaired'),
            waiting_lan: t('safekeep.r_waiting_lan', 'Waiting for local network (Wi-Fi or VPN)'),
            live_view: t('safekeep.r_live_view', 'Paused while live view is open'),
            event_recording: t('safekeep.r_event', 'Paused while an event is recording'),
            recorder_busy: t('safekeep.r_recorder_busy', 'Paused: the recorder needs the card'),
            needs_auth: t('safekeep.r_needs_auth', 'Sign-in expired — reconnect the storage'),
            auth_retry: t('safekeep.r_auth_retry', 'SFTP login rejected — will retry automatically'),
            dest_auth_retry: t('safekeep.r_auth_retry', 'SFTP login rejected — will retry automatically'),
            quota_full: t('safekeep.r_quota_full', 'Storage is full'),
            paused_by_user: t('safekeep.r_paused', 'Paused by you'),
            offline: t('safekeep.r_offline', 'No internet connection'),
            hotspot_is_mobile: t('safekeep.r_hotspot', 'Connected to a phone hotspot (counts as mobile data)'),
            waiting_mobile: t('safekeep.r_waiting_mobile', 'Wi-Fi uploads are turned off for this item'),
            waiting_driving: t('safekeep.r_waiting_driving', 'Waiting until the car is driving'),
            conditions_not_met: t('safekeep.r_conditions', 'Waiting for your custom conditions'),
            conditions_invalid: t('safekeep.r_conditions_invalid', 'Custom conditions are invalid'),
            clock_not_set: t('safekeep.r_clock', 'Waiting for the car clock to be set'),
            on_only_mode: t('safekeep.r_on_only', 'Car is off ("Vehicle on only" mode)'),
            low_12v: t('safekeep.r_low_12v', 'Paused to protect the 12 V battery'),
            parked_time_cap: t('safekeep.r_parked_cap', 'Parked upload time used up for this stop'),
            too_hot: t('safekeep.r_too_hot', 'Paused: head unit is hot'),
            interactive: t('safekeep.r_interactive', 'Paused for blind spot / voice / remote view'),
            backoff: t('safekeep.r_backoff', 'Retrying shortly'),
            rate_limited: t('safekeep.r_rate_limited', 'Storage asked us to slow down; retrying'),
            dest_needs_auth: t('safekeep.r_needs_auth', 'Sign-in expired — reconnect the storage'),
            dest_quota_full: t('safekeep.r_quota_full', 'Storage is full'),
            dest_unavailable: t('safekeep.r_dest_unavailable', 'Storage settings need attention'),
            LOCAL_IO: t('safekeep.r_local_io', 'Waiting for the SD card / file'),
            paused: t('safekeep.r_paused_generic', 'Paused'),
            stopping: t('safekeep.r_paused_generic', 'Paused'),
            yield: t('safekeep.r_yield', 'Waiting behind a higher-priority upload'),
            disabled: t('safekeep.disabled', 'Disabled'),
            NETWORK: t('safekeep.r_network', 'Connection problem; retrying'),
            connection_refused: t('safekeep.r_connection_refused', 'Storage connection refused; check the server address, port and firewall. Retrying automatically.'),
            SESSION_GONE: t('safekeep.r_restarting', 'Restarting the upload'),
            CLOCK_SKEW: t('safekeep.r_clock', 'Waiting for the car clock to be set'),
            PERMANENT: t('safekeep.r_refused', 'The storage refused the upload'),
            CONFLICT: t('safekeep.r_conflict', 'The file changed on the storage; retrying')
        };
        return m[code] || (code ? String(code).replace(/_/g, ' ') : '');
    }

    // A failed upload has stopped retrying, so it gets its own wording. reason is the
    // server's English diagnostic and is never shown.
    function failedText(st) {
        var why = {
            NETWORK: t('safekeep.f_network', 'the connection kept failing'),
            SESSION_GONE: t('safekeep.f_restarting', 'the storage kept dropping the upload'),
            CLOCK_SKEW: t('safekeep.f_clock', 'the car clock is wrong, so the storage refused it'),
            PERMANENT: t('safekeep.f_refused', 'the storage refused the file'),
            CONFLICT: t('safekeep.f_conflict', 'the file kept changing on the storage')
        }[st.errorClass];
        return why ? t('safekeep.s_failed', 'Upload failed: {why}', { why: why }) : t('safekeep.s_failed_plain', 'Upload failed.');
    }

    // The server's message is in the app language; a bare code or no message is never shown.
    function actionError(r) {
        return r.message && r.message !== r.error ? r.message : t('safekeep.err_generic', 'Something went wrong');
    }

    function statusText(st) {
        return {
            saved: t('safekeep.s_saved', 'Saved to your storage.'),
            uploading: t('safekeep.s_uploading', 'Uploading — {p}% done.', { p: st.progress || 0 }),
            queued: t('safekeep.s_queued', 'Queued; it uploads when your rules allow.'),
            waiting: reasonText(st.reason) || t('safekeep.s_waiting', 'Waiting for your upload rules.'),
            failed: failedText(st),
            none: t('safekeep.s_none', 'Not backed up. This kind of clip isn\'t in your SafeKeep rules.')
        }[st.state] || '';
    }

    // Like BYD.utils' dialogs: named by its title, focus inside, Esc closes, focus goes back.
    var sheetSeq = 0;
    function sheet(title, html) {
        var u = window.BYD && BYD.utils && BYD.utils._modalStack ? BYD.utils : null;
        var prevFocus = document.activeElement, id = 'sk-sheet-' + (++sheetSeq);
        var backdrop = document.createElement('div');
        backdrop.className = 'modal-backdrop';
        backdrop.style.display = 'flex';
        var card = document.createElement('div');
        card.className = 'modal-card';
        card.setAttribute('role', 'dialog');
        card.setAttribute('aria-modal', 'true');
        card.setAttribute('aria-labelledby', id);
        card.innerHTML = '<h3 class="soh-modal-title" id="' + id + '">' + esc(title) + '</h3>' + html
            + '<div class="soh-modal-actions" style="flex-wrap:wrap;"></div>';
        backdrop.appendChild(card);
        document.body.appendChild(backdrop);
        var actions = card.querySelector('.soh-modal-actions');
        var entry = { dismiss: close };
        if (u) {
            if (u._ensureModalEscHandler) u._ensureModalEscHandler();
            u._modalStack.push(entry);
        }
        function close() {
            if (!backdrop.parentNode) return;
            backdrop.parentNode.removeChild(backdrop);
            var at = u ? u._modalStack.indexOf(entry) : -1;
            if (at >= 0) u._modalStack.splice(at, 1);
            try { if (prevFocus && prevFocus.focus) prevFocus.focus(); } catch (e) { /* gone */ }
        }
        function add(labelText, cls, fn) {
            var b = document.createElement('button');
            b.className = 'btn ' + (cls || 'btn-secondary');
            b.type = 'button';
            b.textContent = labelText;
            b.onclick = function () { fn(b); };
            actions.appendChild(b);
        }
        // Called once the buttons are in: the dialog itself takes focus, so no button looks picked on touch.
        card.setAttribute('tabindex', '-1');
        card.style.outline = 'none';
        function focus() {
            try { card.focus(); } catch (e) { /* not focusable */ }
        }
        backdrop.addEventListener('click', function (e) { if (e.target === backdrop) close(); });
        return { add: add, close: close, focus: focus };
    }

    function advanced() {
        return !!(window.BYD && BYD.events && BYD.events.listAdvanced === true);
    }

    function openSheet(files, st) {
        var file = files[0], event = files.length > 1;
        st = st || states[file] || { state: 'none' };
        // An event's summary follows the video that sets its state, so its numbers match that video's line.
        var html = '<p>' + esc(statusText(st.own || st)) + '</p>';
        var locked = 0;
        if (event) {
            // One line per video, named by camera; file names only with advanced options.
            var lines = '';
            for (var i = 0; i < files.length; i++) {
                var s = states[files[i]] || { state: 'none' };
                if (s.locked) locked++;
                var parts = [label(s)];
                if (st.locked || st.partly) parts.push(s.locked ? t('safekeep.is_locked', 'Locked') : t('safekeep.not_locked', 'Not locked'));
                lines += '<li>' + esc(i ? t('safekeep.line_front', 'Windshield video') : t('safekeep.line_360', '360° video'))
                    + '<span> · ' + esc(parts.join(' · ')) + '</span></li>';
            }
            html = '<ul class="sk-event-lines">' + lines + '</ul>' + html;
        }
        var s = sheet(event && !advanced() ? t('safekeep.page_title', 'SafeKeep') : file, html);
        if (st.link && /^https?:\/\//i.test(st.link)) s.add(t('safekeep.open_cloud', 'Open in cloud'), 'btn-secondary', function () { window.open(st.link, '_blank'); s.close(); });
        if (files.some(function (f) {
            var own = states[f];
            return !own || (own.state !== 'saved' && own.state !== 'uploading');
        })) {
            s.add(t('safekeep.upload_now', 'Upload now'), 'btn-primary', function () { upload(files, false, s.close); });
            if (metered) s.add(t('safekeep.upload_mobile', 'Upload now on mobile data'), 'btn-secondary', function () { upload(files, true, s.close); });
        }
        if (!event) {
            s.add(st.locked ? t('safekeep.unlock', 'Unlock') : t('safekeep.lock', 'Lock'), 'btn-secondary', function () { lockOne(file, !st.locked, s.close); });
        } else if (locked > 0 && locked < files.length) {
            s.add(states[file] && states[file].locked ? t('safekeep.lock_front_too', 'Lock windshield video too')
                : t('safekeep.lock_360_too', 'Lock 360° video too'), 'btn-secondary', function () { lockEvent(files, true, s.close); });
            s.add(t('safekeep.unlock_event', 'Unlock event'), 'btn-secondary', function () { lockEvent(files, false, s.close); });
        } else {
            s.add(locked ? t('safekeep.unlock_event', 'Unlock event') : t('safekeep.lock_event', 'Lock event'), 'btn-secondary', function () { lockEvent(files, !locked, s.close); });
        }
        s.add(t('common.close', 'Close'), 'btn-secondary', s.close);
        s.focus();
    }

    function lockFullText() {
        return t('safekeep.lock_full', 'Locked-clip space is full — unlock something or raise the limit in SafeKeep.');
    }

    function lockOne(file, on, done) {
        post('/api/safekeep/lock', { file: file, locked: on }).then(function (r) {
            if (!r.success) {
                toast((r.error === 'lock_quota' || r.error === 'lock_full') ? lockFullText() : actionError(r), 'error');
            } else {
                toast(on ? t('safekeep.locked_toast', 'Locked — kept on the car and uploaded first') : t('safekeep.unlocked', 'Unlocked'), 'success');
            }
            done();
            fetchStates();
        });
    }

    // The daemon checks room for every video before locking any; unlock always releases them all.
    function lockEvent(files, on, done) {
        post('/api/safekeep/lock-clips', { files: files, locked: on }).then(function (r) {
            done();
            if (r.success) {
                toast(on ? t('safekeep.event_locked_toast', 'Event locked — both videos kept on the car and uploaded first') : t('safekeep.unlocked', 'Unlocked'), 'success');
            } else if (r.error === 'lock_quota' && r.fits && r.fits.length && r.fits.length < r.needed) {
                noRoom(files, r);
            } else {
                toast(r.error === 'lock_quota' ? lockFullText() : actionError(r), 'error');
            }
            fetchStates();
        });
    }

    // Some room, not enough for the event: nothing was locked.
    function noRoom(files, r) {
        var s = sheet(t('safekeep.event_no_room_title', 'Can\'t lock this event'), '<p>' + esc(t('safekeep.event_no_room_body',
            'Locking an event keeps {needed} videos, but SafeKeep has room for only {fits}. Unlock a recording or raise the limit in SafeKeep.',
            { needed: r.needed, fits: r.fits.length })) + '</p>');
        if (advanced() && r.fits.indexOf(files[0]) >= 0) {
            s.add(t('safekeep.lock_360_only', 'Lock 360° only'), 'btn-secondary', function () { lockOne(files[0], true, s.close); });
        }
        s.add(t('common.ok', 'OK'), 'btn-primary', s.close);
        s.focus();
    }

    function upload(files, mobileOk, done) {
        var todo = [];
        for (var i = 0; i < files.length; i++) {
            var s = states[files[i]];
            if (files.length === 1 || !s || (s.state !== 'saved' && s.state !== 'uploading')) todo.push(files[i]);
        }
        Promise.all(todo.map(function (f) { return post('/api/safekeep/upload', { file: f, mobileOk: mobileOk }); })).then(function (rs) {
            var bad = null;
            for (var j = 0; j < rs.length && !bad; j++) if (!rs[j].success) bad = rs[j];
            if (!bad) toast(t('safekeep.upload_queued', 'Uploading as soon as possible'), 'success');
            else toast(bad.error === 'no_destination' ? t('safekeep.no_storage', 'No storage connected yet') : actionError(bad), 'error');
            done();
            setTimeout(fetchStates, 800);
        });
    }

    // Send one request at a time: a selection can span many pages and paired videos.
    // The existing manual-upload path owns routing, deduplication and safety guards.
    function queueFiles(files) {
        var accepted = 0, failed = 0, firstError = null;
        function next(i) {
            if (i >= files.length) return Promise.resolve();
            return post('/api/safekeep/upload', { file: files[i], mobileOk: false }).then(function (r) {
                if (r.success) accepted++;
                else {
                    failed++;
                    if (!firstError) firstError = r;
                    if (r.httpStatus === 409) {
                        enabled = false;
                        showQueueButton(false);
                        hideAll();
                        scheduleRefresh();
                        failed += files.length - i - 1;
                        return;
                    }
                }
                return next(i + 1);
            });
        }
        return checkEnabled().then(function (on) {
            if (!on) {
                toast(t('safekeep.queue_unavailable', 'SafeKeep is unavailable'), 'error');
                return;
            }
            return next(0).then(function () {
                if (!failed) toast(t('safekeep.queue_accepted', 'Upload requested: {n}', { n: accepted }), 'success');
                else if (accepted) toast(t('safekeep.queue_partial', 'Upload requested for {accepted} videos; {failed} failed',
                    { accepted: accepted, failed: failed }), 'warning');
                else toast(actionError(firstError), 'error');
                setTimeout(fetchStates, 800);
            });
        });
    }

    function toast(msg, type) {
        try { BYD.core.toast(msg, type); } catch (e) { /* no toast container */ }
    }

    document.addEventListener('visibilitychange', function () {
        if (enabled) scheduleRefresh();
    });

    return { decorate: decorate, queueFiles: queueFiles };
})();
