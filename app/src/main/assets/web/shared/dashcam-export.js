// ES5-only — Chrome 58 / Android 7.1 head-unit floor.
// "Save as one video": picked clips from the selection bar joined as the recorded grid or as one camera,
// or, on a card, one camera (re-encoded on the car) or the Dashcam view (clips that can be recomposed from
// the grid + windshield recordings). The whole grid of a single clip is not offered: it would only repeat
// Download. While a save runs, a row above
// the list shows its progress and the list moves to Replays, where the video will appear.
window.DashcamExport = (function () {
    'use strict';

    var API = '/api/recordings/dashcam-view/';
    var ID_RE = /^[a-f0-9]{32}$/i;
    var avail = {};
    var camera = {};
    var CAMERAS = ['front', 'right', 'rear', 'left'];
    var capped = {};
    var asking = false;
    var job = null;
    var pollTimer = 0;
    var resumed = false;
    var ICON = '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">' +
        '<rect x="3" y="3" width="18" height="11" rx="1"/><rect x="3" y="16" width="5" height="5" rx="1"/>' +
        '<rect x="9.5" y="16" width="5" height="5" rx="1"/><rect x="16" y="16" width="5" height="5" rx="1"/></svg>';

    function t(key, fallback, vars) {
        var s = null;
        try { s = (window.BYD && BYD.i18n) ? BYD.i18n.t(key, vars) : null; } catch (e) { s = null; }
        if (!s || s === key) {
            s = fallback;
            if (vars) for (var k in vars) if (vars.hasOwnProperty(k)) s = s.split('{' + k + '}').join(String(vars[k]));
        }
        return s;
    }

    function toast(msg, type) {
        if (window.BYD && BYD.core && BYD.core.toast) BYD.core.toast(msg, type || 'info', 6000);
    }

    function errorText(j, stopped, layout) {
        var code = j && j.code ? String(j.code).replace(/[^a-z_]/g, '') : '';
        var video = isGrid({ layout: layout });
        var failed = video ? t('events.dv_grid_failed', "Couldn't save the video")
            : t('events.dv_failed', "Couldn't save the Dashcam view video");
        // The daemon's error text is English (kept for its log): a coded failure shows catalog text only.
        if (!code) return (j && j.error) || failed;
        if (video && code === 'unavailable') return t('events.dv_grid_unavailable', "This recording can't be saved as one video.");
        var reason = t('events.dv_err_' + code, failed);
        return stopped ? t('events.dv_stopped_' + code, reason) : reason;
    }

    function getJson(url, opts) {
        return fetch(url, opts).then(function (r) {
            return r.json().then(function (j) { return j || {}; }, function () { return { success: false }; });
        }).catch(function () { return { success: false, error: t('errors.network', 'Network error') }; });
    }

    function cardId(card) {
        var id = card.getAttribute('data-recording-key') || '';
        return ID_RE.test(id) ? id.toLowerCase() : null;
    }

    function decorate() {
        var cards = document.querySelectorAll('.recording-card[data-recording-key]');
        var ask = [];
        paintPending();
        for (var i = 0; i < cards.length; i++) {
            var id = cardId(cards[i]);
            if (!id) continue;
            if (avail[id] === true || camera[id] === true) addButton(cards[i], id);
            else if (avail[id] === undefined && ask.length < 50) ask.push(id);
        }
        if (!resumed) {
            resumed = true;
            getJson(API + 'export').then(function (j) {
                if (j && j.job && j.job.state === 'running') { job = j.job; paintAll(); schedulePoll(); }
            });
        }
        if (!ask.length || asking) return;
        asking = true;
        getJson(API + 'available?ids=' + ask.join(',')).then(function (j) {
            asking = false;
            if (!j || j.success !== true) return;
            for (var a = 0; a < ask.length; a++) avail[ask[a]] = false;
            var ids = j.ids || [];
            for (var b = 0; b < ids.length; b++) if (ID_RE.test(ids[b])) avail[String(ids[b]).toLowerCase()] = true;
            var cm = j.camera || [];
            for (var m = 0; m < cm.length; m++) if (ID_RE.test(cm[m])) camera[String(cm[m]).toLowerCase()] = true;
            var cap = j.capped || [];
            for (var c = 0; c < cap.length; c++) if (ID_RE.test(cap[c])) capped[String(cap[c]).toLowerCase()] = true;
            if (ids.length || cm.length) decorate();
        });
    }

    function addButton(card, id) {
        var bar = card.querySelector('.recording-actions');
        if (!bar || bar.querySelector('[data-dv-export]')) return;
        var btn = document.createElement('button');
        btn.className = 'action-btn';
        btn.setAttribute('data-dv-export', id);
        btn.addEventListener('click', function (e) {
            e.stopPropagation();
            onTap(id);
        });
        bar.insertBefore(btn, bar.firstChild);
        paint(btn, id);
    }

    function paint(btn, id) {
        var mine = job && job.sourceId === id;
        var title;
        if (mine && job.state === 'running') {
            btn.innerHTML = '<span style="font-size:10px;font-weight:600">' + (job.paused ? '||' : Math.floor((job.progress || 0) * 100) + '%') + '</span>';
            title = job.paused ? t('events.dv_export_paused', 'Paused while the cameras are busy')
                : isGrid(job) ? t('events.dv_grid_running', 'Saving video… tap to cancel')
                : t('events.dv_export_running', 'Saving Dashcam view… tap to cancel');
        } else if (mine && job.state === 'done' && job.videoUrl) {
            btn.innerHTML = ICON;
            btn.classList.add('dv-ready');
            title = isGrid(job) ? t('events.dv_grid_download', 'Download the video')
                : t('events.dv_export_download', 'Download the Dashcam view video');
        } else {
            btn.innerHTML = ICON;
            btn.classList.remove('dv-ready');
            title = t('events.dv_export', 'Save as one video') + ' — ' + hintFor(id, avail[id] === true ? 'dashcam' : 'camera');
        }
        btn.title = title;
        btn.setAttribute('aria-label', title);
    }

    /** A grid or one-camera save (the generic "video" wording), as opposed to the Dashcam view. */
    function isGrid(j) {
        return !!j && (j.layout === 'grid' || j.layout === 'camera');
    }

    function hintFor(id, layout) {
        if (layout === 'camera') {
            return t('events.dv_camera_hint', 'Saves one camera at its recorded size. It is re-encoded on the car while parked, so it takes about as long as the recording; up to 15 minutes.');
        }
        if (layout === 'grid') {
            return t('events.dv_grid_hint', 'Joins the recording as it was recorded, all cameras, without re-encoding. Runs on the car while parked; up to 60 minutes.');
        }
        var hint = t('events.dv_export_hint', 'Combines the windshield camera and the 360° view into a single file you can share. Runs on the car while parked and may take a few minutes.');
        if (capped[id]) hint += ' ' + t('events.dv_export_capped', 'This clip is longer than 5 minutes: only the first 5 minutes are saved.');
        return hint;
    }

    function paintAll() {
        var btns = document.querySelectorAll('[data-dv-export]');
        for (var i = 0; i < btns.length; i++) paint(btns[i], btns[i].getAttribute('data-dv-export'));
        paintPending();
    }

    // A save stopped by something that passes (recording, ACC on, live view, busy cameras) is kept in
    // this browser as a "not saved yet" row with Try now / Discard, instead of being lost.
    var KEEP_KEY = 'od.dvExport.pending';
    var ACTIVE_KEY = 'od.dvExport.active';
    var RETRYABLE = ['recording', 'acc_on', 'live_view', 'cameras_busy', 'camera_busy', 'codecs_busy',
        'storage_not_ready', 'index', 'busy'];

    function store(key, value) {
        try {
            if (value) localStorage.setItem(key, JSON.stringify(value));
            else localStorage.removeItem(key);
        } catch (e) { /* private mode: the row just doesn't survive a reload */ }
    }

    function load(key) {
        var v = null;
        try { v = JSON.parse(localStorage.getItem(key) || 'null'); } catch (e) { v = null; }
        if (!v || !v.req || ['grid', 'camera', 'dashcam'].indexOf(v.req.layout) < 0) return null;
        if (v.req.layout === 'camera' && CAMERAS.indexOf(v.req.camera) < 0) return null;
        var ids = v.req.ids;
        if (ids && (!ids.length || ids.length > 500)) return null;
        for (var i = 0; ids && i < ids.length; i++) if (!ID_RE.test(ids[i])) return null;
        if (!ids && !ID_RE.test(v.req.id || '')) return null;
        return v;
    }

    function retryable(code) {
        return RETRYABLE.indexOf(String(code || '')) >= 0;
    }

    function keep(req, code) {
        // Keep the fingerprint and exact interval as well as the camera when retrying an excerpt.
        store(KEEP_KEY, { req: req, code: code });
    }

    /** Row above the list (it survives list re-renders): a running save, or one kept to try again. */
    function paintPending() {
        var row = document.getElementById('dvPending');
        var running = job && job.state === 'running';
        var kept = running ? null : load(KEEP_KEY);
        if (!running && !kept) {
            if (row && row.parentNode) row.parentNode.removeChild(row);
            return;
        }
        var list = document.getElementById('recordingsList');
        if (!list || !list.parentNode) return;
        var mode = running ? 'running' : 'kept';
        if (row && row.getAttribute('data-mode') !== mode) {
            row.parentNode.removeChild(row);
            row = null;
        }
        if (!row) {
            row = document.createElement('div');
            row.id = 'dvPending';
            row.setAttribute('data-mode', mode);
            row.setAttribute('role', 'status');
            row.style.cssText = 'display:flex;flex-wrap:wrap;align-items:center;gap:12px;margin:0 0 12px 0;padding:12px 14px;' +
                'border:1px dashed var(--border-color, rgba(128,128,128,.5));border-radius:12px';
            var text = document.createElement('div');
            text.style.cssText = 'flex:1;min-width:180px;font-size:14px;line-height:1.4';
            var title = document.createElement('div');
            title.style.fontWeight = '600';
            var where = document.createElement('div');
            where.style.cssText = 'opacity:.75;font-size:13px';
            text.appendChild(title);
            text.appendChild(where);
            row.appendChild(text);
            if (running) {
                row.appendChild(rowButton(t('common.cancel', 'Cancel'), 'btn btn-secondary', cancelJob));
            } else {
                row.appendChild(rowButton(t('events.dv_discard', 'Discard'), 'btn btn-secondary', function () {
                    store(KEEP_KEY, null);
                    paintPending();
                }));
                row.appendChild(rowButton(t('events.dv_try_now', 'Try now'), 'btn btn-primary', tryKept));
            }
            list.parentNode.insertBefore(row, list);
        }
        var lines = row.firstChild;
        if (running) {
            lines.firstChild.textContent = job.paused
                ? t('events.dv_export_paused', 'Paused while the cameras are busy')
                : t('events.dv_pending', 'Saving video… {pct}%', { pct: Math.floor((job.progress || 0) * 100) });
            lines.lastChild.textContent = t('events.dv_pending_where', 'It will appear in Replays when it is done.');
        } else {
            lines.firstChild.textContent = t('events.dv_kept_title', 'Video not saved yet');
            lines.lastChild.textContent = errorText({ code: kept.code }, true, kept.req && kept.req.layout);
        }
    }

    function rowButton(text, cls, onClick) {
        var b = document.createElement('button');
        b.type = 'button';
        b.className = cls;
        b.textContent = text;
        b.addEventListener('click', onClick);
        return b;
    }

    function tryKept() {
        var kept = load(KEEP_KEY);
        if (!kept) { paintPending(); return; }
        if (job && job.state === 'running') {
            toast(t('events.dv_err_busy', 'An export is already running.'), 'warning');
            return;
        }
        start(kept.req);
    }

    function cancelJob() {
        getJson(API + 'cancel', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}' });
    }

    /** Shows Replays for every date, where the saved video lands. */
    function showReplays() {
        var ev = window.BYD && BYD.events;
        if (!ev || !ev.setFilter) return;
        if (ev.selectedDate) {
            ev.selectedDate = null;
            var days = document.querySelectorAll('.calendar-day.selected');
            for (var i = 0; i < days.length; i++) {
                days[i].classList.remove('selected');
                days[i].setAttribute('aria-pressed', 'false');
            }
            if (ev.updateCalendarButton) ev.updateCalendarButton();
        }
        ev.setFilter('replay');
    }

    function download(url) {
        var a = document.createElement('a');
        a.href = url;
        a.download = '';
        document.body.appendChild(a);
        a.click();
        document.body.removeChild(a);
    }

    function onTap(id) {
        if (job && job.sourceId === id && job.state === 'running') {
            cancelJob();
            return;
        }
        if (job && job.sourceId === id && job.state === 'done' && job.videoUrl) {
            download(job.videoUrl);
            return;
        }
        if (job && job.state === 'running') {
            toast(t('events.dv_err_busy', 'An export is already running.'), 'warning');
            return;
        }
        var layouts = [];
        if (camera[id] === true) layouts.push('camera');
        if (avail[id] === true) layouts.push('dashcam');
        choose(id, layouts).then(function (opt) {
            if (opt) start(request({ id: id }, opt));
        });
    }

    /** Several picked recordings (selection bar), joined as the grid. */
    function joinSelected(keys) {
        var ids = [];
        for (var i = 0; i < keys.length; i++) {
            var k = String(keys[i] || '').toLowerCase();
            if (ID_RE.test(k) && ids.indexOf(k) < 0) ids.push(k);
        }
        if (!ids.length) return;
        if (job && job.state === 'running') {
            toast(t('events.dv_err_busy', 'An export is already running.'), 'warning');
            return;
        }
        // One camera only when every picked clip's sidecar proves its tiles (per /available).
        var oneCamera = true;
        for (var j = 0; j < ids.length; j++) if (camera[ids[j]] !== true) oneCamera = false;
        choose(null, oneCamera ? ['grid', 'camera'] : ['grid']).then(function (opt) {
            if (!opt) return;
            start(request({ ids: ids }, opt));
            if (window.BYD && BYD.events && BYD.events.exitSelectMode) BYD.events.exitSelectMode();
        });
    }

    function request(req, opt) {
        req.layout = opt.layout;
        req.audio = opt.audio;
        if (opt.layout === 'camera') req.camera = opt.camera;
        return req;
    }

    function layoutLabel(layout) {
        if (layout === 'grid') return t('events.dv_layout_grid', 'All cameras (2×2 grid)');
        if (layout === 'camera') return t('events.dv_layout_camera', 'One camera');
        return t('events.dv_layout_dashcam', 'Dashcam view');
    }

    function dialog(title, cancel) {
        var previous = document.activeElement;
        var back = document.createElement('div');
        back.className = 'modal-backdrop';
        var card = document.createElement('div');
        card.className = 'modal-card';
        card.setAttribute('role', 'dialog');
        card.setAttribute('aria-modal', 'true');
        card.setAttribute('aria-label', title);
        var h = document.createElement('h3');
        h.className = 'soh-modal-title';
        h.textContent = title;
        card.appendChild(h);
        back.appendChild(card);
        back.addEventListener('click', function (e) { if (e.target === back) cancel(); });
        back.addEventListener('keydown', function (e) {
            e.stopPropagation();
            if (e.key === 'Escape') cancel();
            if (e.key !== 'Tab') return;
            var controls = card.querySelectorAll('button:enabled,input:enabled,select:enabled');
            var first = controls[0], last = controls[controls.length - 1];
            if (e.shiftKey && e.target === first) { e.preventDefault(); last.focus(); }
            if (!e.shiftKey && e.target === last) { e.preventDefault(); first.focus(); }
        });
        document.body.appendChild(back);
        return { card: card, close: function () {
            back.remove();
            if (previous && previous.focus) previous.focus();
        } };
    }

    /** Single downloads stay inside the user's click. Only an explicit whole-event choice fans out. */
    function chooseDownload(rec, partners, save) {
        var modal = dialog(t('common.download', 'Download'), function () { modal.close(); });
        modal.card.classList.add('clip-download');
        function option(text, action) {
            var button = document.createElement('button');
            button.type = 'button';
            button.className = 'btn btn-secondary';
            button.textContent = text;
            button.onclick = function () { modal.close(); action(); };
            modal.card.appendChild(button);
            return button;
        }
        var files = [rec].concat(partners);
        files.forEach(function (file, i) {
            var name = i ? t('tlview.sourceOem', 'Windshield') : t('tlview.sourceMosaic', '360°');
            if (i && partners.length > 1) name += ' ' + i;
            option(name + ' · ' + BYD.events._sizeText(file.size, file.sizeFormatted), function () { save(file); });
        });
        var total = files.reduce(function (sum, file) { return sum + file.size; }, 0);
        option(t('events.clip_whole_event', 'Whole event') + ' · ' + BYD.events._sizeText(total, rec.eventSizeFormatted), function () {
            save(rec);
            partners.forEach(function (file, i) { setTimeout(function () { save(file); }, 700 * (i + 1)); });
        });
        option(t('common.cancel', 'Cancel'), function () {});
        modal.card.querySelector('button').focus();
    }

    function bindExcerpt(video) {
        var button = document.getElementById('clipExcerpt');
        if (!button) return;
        function clear() {
            button.hidden = true;
            button.onclick = null;
        }
        video.addEventListener('emptied', clear);
        video.addEventListener('loadedmetadata', function () {
            clear();
            var rec = BYD.events._activeRecording;
            if (!rec) return;
            var file = BYD.events._sourceFile(rec);
            if (!ID_RE.test(file.id) || !Number.isSafeInteger(file.size) || file.size <= 0
                    || !Number.isSafeInteger(file.mp4Mtime) || file.mp4Mtime < 0
                    || !Number.isFinite(video.duration) || video.duration < 1
                    || ['sentry', 'proximity', 'normal'].indexOf(file.type) < 0) return;
            button.hidden = false;
            button.onclick = function () { excerpt(file, video); };
        });
    }

    function excerpt(file, video) {
        if (job && job.state === 'running') {
            toast(t('events.dv_err_busy', 'An export is already running.'), 'warning');
            return;
        }
        var resume = !video.paused;
        var rec = BYD.events._activeRecording;
        video.pause();
        var range = { duration: Math.floor(video.duration * 10) / 10, time: video.currentTime, bytes: file.size };
        choose(file.id, camera[file.id] ? ['grid', 'camera'] : ['grid'], range).then(function (opt) {
            if (rec !== BYD.events._activeRecording || BYD.events._sourceFile(rec) !== file) return;
            if (!opt) {
                if (resume) Promise.resolve(video.play()).catch(function () {});
                return;
            }
            BYD.events.closeVideo();
            start(request({ id: file.id, fp: file.size + '-' + file.mp4Mtime,
                startMs: opt.startMs, endMs: opt.endMs }, opt));
        });
    }

    /** Full exports and single-clip excerpts share camera, sound and job controls. */
    function choose(id, layouts, range) {
        return new Promise(function (resolve) {
            var modal = dialog(range ? t('events.clip_excerpt', 'Save excerpt')
                : t('events.dv_export', 'Save as one video'), function () { done(null); });
            var card = modal.card;
            if (range) card.id = 'excerptDialog';
            var hint = document.createElement('p');
            hint.style.cssText = 'margin:0 0 12px 0;font-size:14px;line-height:1.5;color:var(--text-secondary, var(--text-primary))';
            card.appendChild(hint);
            var picked = layouts[0];
            function label(text, input) {
                var l = document.createElement('label');
                l.style.cssText = 'display:flex;align-items:center;gap:8px;margin:0 0 10px 0;font-size:14px';
                l.appendChild(input);
                l.appendChild(document.createTextNode(text));
                card.appendChild(l);
                return input;
            }
            var cam = document.createElement('select');
            cam.style.cssText = 'margin-left:auto';
            for (var c = 0; c < CAMERAS.length; c++) {
                var o = document.createElement('option');
                o.value = CAMERAS[c];
                o.textContent = t('events.dv_cam_' + CAMERAS[c], CAMERAS[c].charAt(0).toUpperCase() + CAMERAS[c].slice(1));
                cam.appendChild(o);
            }
            var camRow = null;
            var from, to;
            function boundary(text, value) {
                var field = document.createElement('input');
                field.type = 'number';
                field.step = '0.1';
                field.required = true;
                field.min = '0';
                field.max = String(range.duration);
                field.value = value.toFixed(1);
                field.addEventListener('input', update);
                return label(text, field);
            }
            function update() {
                hint.textContent = hintFor(id, picked);
                if (range) {
                    var seconds = to.valueAsNumber - from.valueAsNumber;
                    var valid = from.validity.valid && to.validity.valid && Math.round(seconds * 1000) >= 1000;
                    var tooLong = seconds > (picked === 'camera' ? 900 : 3600);
                    ok.disabled = !valid || tooLong;
                    if (picked === 'grid') {
                        hint.textContent = t('events.clip_range_hint', 'Save to Replays while parked. The copy may start at the preceding keyframe.');
                        if (!ok.disabled) hint.textContent += ' ≈ ' + BYD.events._sizeText(range.bytes * seconds / range.duration);
                    }
                    if (!valid) hint.textContent = t('events.clip_range_invalid', 'Select at least one second within this recording.');
                    else if (tooLong) hint.textContent = t('events.dv_err_range_' + picked, hint.textContent);
                }
                if (camRow) camRow.style.display = picked === 'camera' ? 'flex' : 'none';
            }
            if (layouts.length > 1) {
                for (var i = 0; i < layouts.length; i++) {
                    var r = document.createElement('input');
                    r.type = 'radio';
                    r.name = 'dvLayout';
                    r.value = layouts[i];
                    r.checked = i === 0;
                    r.addEventListener('change', function (e) { picked = e.target.value; update(); });
                    label(layoutLabel(layouts[i]), r);
                }
            }
            if (layouts.indexOf('camera') >= 0) {
                label(t('events.dv_camera', 'Camera'), cam);
                camRow = cam.parentNode;
                // The select goes after its text.
                camRow.appendChild(cam);
            }
            if (range) {
                var begin = Math.min(Math.floor(range.time), Math.max(0, range.duration - 15));
                from = boundary(t('events.clip_from', 'Start (seconds)'), begin);
                to = boundary(t('events.clip_to', 'End (seconds)'), Math.min(range.duration, begin + 15));
            }
            var sound = document.createElement('input');
            sound.type = 'checkbox';
            sound.checked = true;
            label(t('events.dv_audio', 'Include sound (when recorded)'), sound);
            var actions = document.createElement('div');
            actions.className = 'soh-modal-actions';
            var cancel = document.createElement('button');
            cancel.type = 'button';
            cancel.className = 'btn btn-secondary';
            cancel.textContent = t('common.cancel', 'Cancel');
            var ok = document.createElement('button');
            ok.type = 'button';
            ok.className = 'btn btn-primary';
            ok.textContent = t('events.dv_export_confirm', 'Save video');
            actions.appendChild(cancel);
            actions.appendChild(ok);
            card.appendChild(actions);
            update();
            function done(v) {
                modal.close();
                resolve(v);
            }
            cancel.addEventListener('click', function () { done(null); });
            ok.addEventListener('click', function () {
                var opt = { layout: picked, camera: cam.value, audio: sound.checked };
                if (range) {
                    opt.startMs = Math.round(from.valueAsNumber * 1000);
                    opt.endMs = Math.round(to.valueAsNumber * 1000);
                }
                done(opt);
            });
            (from || ok).focus();
        });
    }

    function start(req) {
        getJson(API + (req.fp ? 'excerpt' : 'export'), {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(req)
        }).then(function (j) {
            if (!j || j.success !== true || !j.job) {
                // Refused for a passing reason: keep it to try again rather than lose the picks.
                if (j && retryable(j.code)) { keep(req, j.code); showReplays(); paintPending(); }
                toast(errorText(j, false, req.layout), 'error');
                return;
            }
            job = j.job;
            store(KEEP_KEY, null);
            store(ACTIVE_KEY, { req: req });
            showReplays();
            paintAll();
            schedulePoll();
        });
    }

    function schedulePoll() {
        if (pollTimer) return;
        pollTimer = setTimeout(function () {
            pollTimer = 0;
            getJson(API + 'export').then(function (j) {
                var was = job;
                if (j && j.success === true && j.job) job = j.job;
                paintAll();
                if (!job) return;
                if (job.state === 'running') {
                    if (job.paused && was && was.state === 'running' && !was.paused) {
                        toast(t('events.dv_export_paused', 'Paused while the cameras are busy'), 'info');
                    }
                    schedulePoll();
                    return;
                }
                if (!was || was.state !== 'running') return;
                var active = load(ACTIVE_KEY);
                store(ACTIVE_KEY, null);
                if (job.state === 'failed' && active && retryable(job.code)) {
                    keep(active.req, job.code);
                    paintPending();
                }
                if (job.state === 'done' && window.BYD && BYD.events && BYD.events.loadRecordings) BYD.events.loadRecordings(true);
                if (job.state === 'done' && job.note === 'storage_nearly_full') {
                    toast(t('events.dv_export_ready_full', 'Saved — note: storage is nearly full, older clips may be removed. Tap the button again to download.'), 'warning');
                } else if (job.state === 'done' && (!job.sourceId || isGrid(job))) {
                    toast(t('events.dv_grid_ready', 'Video saved. It is at the top of Replays.'), 'success');
                } else if (job.state === 'done') {
                    toast(t('events.dv_export_ready', 'Dashcam view saved to Replays. Tap the button again to download.'), 'success');
                } else if (job.state === 'cancelled') {
                    toast(t('events.dv_export_cancelled', 'Export cancelled.'), 'info');
                } else {
                    toast(errorText(job, true, job.layout), 'error');
                }
            });
        }, 1500);
    }

    return { decorate: decorate, joinSelected: joinSelected, bindExcerpt: bindExcerpt, chooseDownload: chooseDownload };
})();
