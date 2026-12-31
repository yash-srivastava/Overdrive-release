/**
 * Parking Intelligence page — list + drill-in detail, in the charging.html
 * idiom: a "Parked now" tile (.r-hero), quick range filters (filter-tabs),
 * full-width session rows grouped by day-header, and a detail view with
 * detail-header / detail-summary / summary-cards.
 *
 * Data: /api/parking/* (ParkingApiHandler). Images are fetched through
 * window.fetch (auth.js injects the JWT) and shown via object URLs, exactly
 * how events.js loads thumbnails.
 *
 * Routes (hash): ''  → list;  '#/session/<id>' → detail.
 * Old-WebView note (Chrome 58): no optional chaining, no Array.flat.
 */
(function () {
    'use strict';

    var PAGE = 24;
    var state = {
        status: null, days: 30, offset: 0, total: 0, loading: false,
        sessions: [], blobs: [], listRequest: 0,
        detailRequest: 0, detailId: null, navLoading: false, detail: null,
        readingId: null
    };

    // New interface (parking-simple.js, #1944): 'simple' or 'advanced', null in classic.
    function newInterface() { return window.ParkingSimple ? ParkingSimple.mode() : null; }
    function drawNew() { if (window.ParkingSimple) ParkingSimple.draw(); }

    // ---------------------------------------------------------------- i18n / utils

    function t(key, vars) {
        var v = (window.BYD && BYD.i18n) ? BYD.i18n.t(key, vars) : null;
        return (v == null || v === key) ? fallback(key, vars) : v;
    }
    var FALLBACK = {
        'parking.now_parked': 'Parked now', 'parking.live_tag': 'LIVE', 'parking.parked_for': 'Parked for {d}', 'parking.stat_parked_for': 'Parked for',
        'parking.no_sessions_title': 'No parking sessions yet', 'parking.no_sessions': 'The first one is created the next time the car is switched off.',
        'parking.no_sessions_range': 'No parking sessions in this range.', 'parking.disabled_title': 'Parking Intelligence is off',
        'parking.disabled_body': 'When on, every switch-off opens a parking session: where the car is, a four-camera still after you walk away, which vehicles arrived or left next to you while Sentry watched, and a "Back at car" summary when you return.',
        'parking.unknown_place': 'Location unavailable', 'parking.events_n': '{n} events', 'parking.neighbours_n': '{n} neighbours',
        'parking.gps_fresh': 'Location was current when parked', 'parking.gps_recent': 'Location was a few minutes old when parked', 'parking.gps_stale': 'Location may be old — garage?', 'parking.gps_unknown': 'No GPS signal',
        'parking.gps_short_fresh': 'Current when parked', 'parking.gps_short_recent': 'A few minutes old', 'parking.gps_short_stale': 'May be old — garage?', 'parking.gps_short_unknown': 'No signal',
        'parking.sentry_armed': 'Sentry armed', 'parking.sentry_lock_wait': 'Waiting for lock', 'parking.sentry_pipeline_down': 'Camera off',
        'parking.sentry_suppressed_safe_zone': 'Safe zone', 'parking.sentry_suppressed_schedule': 'Outside schedule',
        'parking.sentry_surveillance_off': 'Sentry off', 'parking.sentry_vehicle_on_only': 'Vehicle-on only', 'parking.sentry_unknown': 'Sentry unknown',
        'parking.back': 'All sessions', 'common.nav_previous': 'Previous', 'common.nav_next': 'Next', 'parking.started': 'Parked', 'parking.ended': 'Returned', 'parking.duration': 'Duration',
        'parking.trigger': 'Return signal', 'parking.stills': 'Stills', 'parking.arrived': 'Arrived', 'parking.returned': 'Returned',
        'parking.no_stills': 'No stills for this session', 'parking.signage': 'Garage signage',
        'parking.signage_pending': 'Not read yet — reads about two minutes after the next drive starts, or while charging.',
        'parking.signage_unavailable': 'Signage reading needs the OCR models (models/signage_*.tflite).',
        'parking.signage_skipped': 'No frames were available to read.', 'parking.signage_none': 'No level / zone / bay text found.',
        'parking.signage_confidence': 'confidence {p}%', 'parking.read_again': 'Read again', 'parking.neighbours': 'Neighbours',
        'parking.signage_state_pending': 'Pending', 'parking.signage_state_done': 'Not found', 'parking.signage_state_skipped': 'No frames',
        'parking.signage_reading': 'Reading signs…', 'parking.signage_state_reading': 'Reading',
        'parking.signage_level': 'Level {n}', 'parking.signage_roof': 'Roof', 'parking.signage_zone': 'Zone {zone}', 'parking.signage_bay': 'Bay {bay}',
        'parking.signage_ground': 'G', 'parking.signage_basement': 'B{n}',
        'vehicle.day_compact': 'd',
        'parking.signage_state_unavailable': 'No models', 'status.on': 'ON', 'status.off': 'OFF',
        'parking.no_neighbours': 'No neighbouring vehicles were tracked. Sentry must be armed for this.',
        'parking.side_front': 'Front', 'parking.side_right': 'Right', 'parking.side_rear': 'Rear', 'parking.side_left': 'Left',
        'parking.status_present_on_arrival': 'Already there', 'parking.status_arrived': 'Arrived', 'parking.status_departed': 'Left',
        'parking.status_still_there': 'Still there', 'parking.status_left_unknown': 'Left (time unknown)', 'parking.status_passed': 'Passed close',
        'parking.arrived_at': 'Arrived {t}', 'parking.left_at': 'Left {t}', 'parking.last_seen': 'Last seen {t}', 'parking.clip': 'clip', 'parking.clip_unavailable': 'This recording is unavailable.',
        'parking.events': 'Sentry events', 'parking.no_events': 'No Sentry events during this session.', 'parking.open_events': 'Recordings',
        'parking.delete': 'Delete session', 'parking.delete_confirm': 'Delete this session, its stills and frames?', 'parking.deleted': 'Session deleted',
        'parking.delete_failed': 'Could not delete (open session?)', 'parking.enabled_toast': 'Parking Intelligence turned on',
        'errors.load_failed': 'Failed to load',
        'parking.enable_failed': 'Could not save setting', 'parking.requeued': 'Signage read queued', 'parking.requeue_failed': 'Not running — enable Parking Intelligence first',
        'parking.trigger_door_open': 'door opened', 'parking.trigger_unlock': 'unlocked', 'parking.trigger_acc_on': 'car switched on',
        'parking.trigger_drive_away': 'drove away',
        'parking.trigger_recovered': 'recovered after restart', 'parking.trigger_superseded': 'superseded', 'parking.unconfirmed': 'unconfirmed',
        'parking.map': 'Map', 'parking.kind_close_pass': 'Close pass', 'parking.vehicle': 'Vehicle', 'parking.bike': 'Bike', 'parking.person': 'Person', 'parking.animal': 'Animal',
        'parking.status_paused': 'On · not running', 'parking.load_more': 'Load more sessions', 'parking.filter_all': 'All', 'parking.filter_days_90': '90 Days',
        'parking.enable': 'Turn on Parking Intelligence', 'parking.gps_label': 'GPS', 'parking.sentry_label': 'Sentry',
        'parking.energy_used': 'Energy used', 'parking.energy_battery_delta': '{delta}% battery', 'parking.soc_charged': 'Charged while parked',
        'parking.battery_rise': 'Battery level',
        'trip.filter.days_7': '7 Days', 'trip.filter.days_30': '30 Days'
    };
    FALLBACK['tlview.watchSession'] = 'Watch this session';
    function fallback(key, vars) {
        var s = FALLBACK[key] || key;
        if (vars) s = s.replace(/\{(\w+)\}/g, function (m, n) { return vars[n] != null ? vars[n] : m; });
        return s;
    }
    function esc(s) {
        return String(s == null ? '' : s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;');
    }
    function $(id) { return document.getElementById(id); }
    function toast(msg, type) { if (window.BYD && BYD.core && BYD.core.toast) BYD.core.toast(msg, type || 'info'); }
    function lang() { return (window.BYD && BYD.i18n && BYD.i18n.getLang) ? BYD.i18n.getLang() : undefined; }

    function fmtDur(ms) {
        var mins = Math.max(0, Math.floor(ms / 60000));
        var h = Math.floor(mins / 60), m = mins % 60;
        if (h >= 48) {
            var dl = t('vehicle.day_compact');
            return Math.floor(h / 24) + (dl === 'd' ? dl : ' ' + dl) + ' ' + (h % 24) + BYD.units.hourSuffix(true);
        }
        var s = BYD.units.minuteSuffix(true, true);
        if (h > 0) return h + BYD.units.hourSuffix(true) + ' ' + (m < 10 ? '0' : '') + m + s;
        return m + s;
    }
    function fmtTime(ms) { return ms ? BYD.clock.time(ms, lang()) : ''; }
    var DAY_FORMAT = { weekday: 'long', month: 'short', day: 'numeric' };
    function fmtDay(ms, formatter) {
        var date = new Date(ms);
        // Intl.format throws for invalid dates; keep the original Date fallback.
        if (formatter && !isNaN(date.getTime())) return formatter.format(date);
        return date.toLocaleDateString(lang(), DAY_FORMAT);
    }
    function fmtDate(ms) { return new Date(ms).toLocaleDateString(lang(), { weekday: 'long', month: 'long', day: 'numeric' }); }

    function placeOf(s) {
        if (s.safeZone) return s.safeZone;
        if (s.place && (s.place.short || s.place.displayName)) return s.place.short || s.place.displayName;
        // Same fallback as the "Parked" notification: a fix without a resolved
        // address (geocoding off, or no internet in the garage) is still a
        // location — never call it unavailable while a map link exists.
        if (s.gps && s.gps.lat != null && s.gps.lng != null) return s.gps.lat.toFixed(5) + ', ' + s.gps.lng.toFixed(5);
        return null;
    }
    // Built from level / zone / bay like the "Parked" push; stored values stay English ("Level 2", "Roof", "G", "B2").
    function signageLabel(sig) {
        var parts = [], lv = sig.level || '', m = /^Level (\d+)$/.exec(lv), b = /^B(\d+)$/.exec(lv);
        if (m) parts.push(t('parking.signage_level', { n: m[1] }));
        else if (lv === 'Roof') parts.push(t('parking.signage_roof'));
        else if (lv === 'G') parts.push(t('parking.signage_ground'));
        else if (b) parts.push(t('parking.signage_basement', { n: b[1] }));
        else if (lv) parts.push(lv);
        if (sig.zone) parts.push(t('parking.signage_zone', { zone: sig.zone }));
        if (sig.bay) parts.push(t('parking.signage_bay', { bay: sig.bay }));
        return parts.length ? parts.join(' · ') : (sig.label || '');
    }
    function levelOf(s) { return (s.signage && s.signage.found && s.signage.label) ? signageLabel(s.signage) : null; }
    function gpsQuality(s) { return (s.gps && s.gps.quality) || 'UNKNOWN'; }
    function mapsUrl(s) {
        return (s.gps && s.gps.lat != null && s.gps.lng != null)
            ? 'https://maps.google.com/?q=' + s.gps.lat.toFixed(6) + ',' + s.gps.lng.toFixed(6) : null;
    }
    function triggerLabel(tr) { return tr ? t('parking.trigger_' + tr) : ''; }

    // SVG glyphs (lucide, 24-box) for the rows, chips and detail cards — same shapes the trips page uses.
    var ICON = {
        pin: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M12 21s-6-5.5-6-10a6 6 0 0 1 12 0c0 4.5-6 10-6 10z"/><circle cx="12" cy="11" r="2"/></svg>',
        car: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="3" y="11" width="18" height="8" rx="2"/><path d="M5 11l2-5h10l2 5"/><circle cx="7.5" cy="19" r="1.5"/><circle cx="16.5" cy="19" r="1.5"/></svg>',
        shield: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/></svg>',
        satellite: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="2"/><path d="M8.46 15.54A5 5 0 0 1 7 12a5 5 0 0 1 1.46-3.54"/><path d="M15.54 8.46A5 5 0 0 1 17 12a5 5 0 0 1-1.46 3.54"/><path d="M5.64 18.36A9 9 0 0 1 3 12a9 9 0 0 1 2.64-6.36"/><path d="M18.36 5.64A9 9 0 0 1 21 12a9 9 0 0 1-2.64 6.36"/></svg>',
        level: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="3" y="3" width="18" height="18" rx="3"/><path d="M9 17V7h4a3 3 0 0 1 0 6H9"/></svg>',
        video: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="m22 8-6 4 6 4V8Z"/><rect width="14" height="12" x="2" y="6" rx="2"/></svg>',
        camera: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M23 19a2 2 0 0 1-2 2H3a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h4l2-3h6l2 3h4a2 2 0 0 1 2 2z"/><circle cx="12" cy="13" r="4"/></svg>',
        battery: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="2" y="7" width="16" height="10" rx="2" ry="2"/><line x1="22" y1="11" x2="22" y2="13"/></svg>',
        back: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M19 12H5"/><path d="m12 19-7-7 7-7"/></svg>',
        prev: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="m15 18-6-6 6-6"/></svg>',
        next: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="m9 18 6-6-6-6"/></svg>',
        trash: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M3 6h18"/><path d="M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6"/><path d="M8 6V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2"/></svg>',
        map: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><polygon points="1 6 1 22 8 18 16 22 23 18 23 2 16 6 8 2 1 6"/><line x1="8" y1="2" x2="8" y2="18"/><line x1="16" y1="6" x2="16" y2="22"/></svg>',
        calendar: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="3" y="5" width="18" height="16" rx="2"/><path d="M16 3v4M8 3v4M3 10h18"/></svg>',
        chevron: '<svg class="park-chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="m9 18 6-6-6-6"/></svg>',
        person: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2"/><circle cx="12" cy="7" r="4"/></svg>',
        bike: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="18.5" cy="17.5" r="3.5"/><circle cx="5.5" cy="17.5" r="3.5"/><circle cx="15" cy="5" r="1"/><path d="M12 17.5V14l-3-3 4-3 2 3h2"/></svg>',
        paw: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="11" cy="4" r="2"/><circle cx="18" cy="8" r="2"/><circle cx="20" cy="16" r="2"/><path d="M9 10a5 5 0 0 1 5 5v3.5a3.5 3.5 0 0 1-6.84 1.045Q6.52 17.48 4.46 16.84A3.5 3.5 0 0 1 5.5 10Z"/></svg>'
    };
    // Every glyph sits next to its text label, so assistive tech skips it.
    Object.keys(ICON).forEach(function (k) { ICON[k] = ICON[k].replace('<svg ', '<svg aria-hidden="true" '); });

    // Session-row reading cell (charging.js session-metric idiom): glyph, value, label.
    function metric(icon, value, label, cls) {
        return '<div class="park-metric' + (cls ? ' ' + cls : '') + '">' + ICON[icon] +
            '<div class="park-metric-copy"><div class="park-metric-value">' + esc(value) + '</div>' +
            '<div class="park-metric-label">' + esc(label) + '</div></div></div>';
    }
    // Short value under a "GPS" label; the hero line keeps the full text.
    // shortcut: English only until the translation sheets add parking.gps_short_*; other languages keep their full label.
    function gpsShort(q) { return t(((lang() || 'en') === 'en' ? 'parking.gps_short_' : 'parking.gps_') + q.toLowerCase()); }
    function gpsText(s) {
        var q = gpsQuality(s);
        var label = gpsShort(q);
        // Same hint as the notification: a coarse (cell / Wi-Fi) fix gets its radius.
        var acc = s.gps && s.gps.accuracy;
        if (q !== 'UNKNOWN' && acc >= 100) label += ' (±' + Math.round(acc) + ' m)';
        return label;
    }
    function sentryChip(s) {
        var st = s.sentryState || 'unknown';
        var cls = st === 'armed' ? ' armed' : (st === 'lock_wait' ? '' : ' warn');
        return '<span class="park-chip park-chip--sentry' + cls + '">' + ICON.shield + '<span>' + esc(t('parking.sentry_' + st)) + '</span></span>';
    }
    // Energy (session.energy from ParkingSession.toJson / the live enrichment):
    //   kwh        signed net change, BMS pair first, else the SoC estimate
    //   socDelta   signed SoC change when both SoC bookends exist
    //   source     'bms' | 'soc'   (a '≈' marks the estimate)
    //   measurable above the source's noise floor — a flat reading is hidden,
    //              never shown as "0": the polled SoC gauge is whole-percent.
    //   charged    it rose and the car charged; a rise without a charge shows the level only
    function roseUncharged(e) { return !e.charged && (e.kwh != null ? e.kwh : e.socDelta) > 0; }
    function hasEnergy(s) {
        var e = s.energy;
        if (!e || !e.measurable) return false;
        return roseUncharged(e) ? e.socDelta >= 0.5 : (e.kwh != null || e.socDelta != null);
    }
    function fmtEnergy(s) {
        if (!hasEnergy(s)) return null;
        var e = s.energy, parts = [];
        if (e.kwh != null && !roseUncharged(e)) {
            // "≈" leads for the SoC-derived estimate: "≈−0.66 kWh", never "−≈0.66".
            parts.push((e.source === 'soc' ? '≈' : '') + (e.kwh > 0 ? '+' : '−') + Math.abs(e.kwh).toFixed(2) + ' kWh');
        }
        // SoC only when the gauge itself moved (whole-percent on most trims): a
        // real BMS draw with a flat SoC must not print "−0.0% SoC" beside it.
        if (e.socDelta != null && Math.abs(e.socDelta) >= 0.5) {
            parts.push(t('parking.energy_battery_delta', { delta: (e.socDelta > 0 ? '+' : '−') + Math.abs(e.socDelta).toFixed(1) }));
        }
        return parts.join(' · ');
    }
    function energyLabel(s) {
        return t(s.energy.charged ? 'parking.soc_charged' : roseUncharged(s.energy) ? 'parking.battery_rise' : 'parking.energy_used');
    }
    function tag(text, cls) { return '<span class="pk-tag' + (cls ? ' ' + cls : '') + '">' + esc(text) + '</span>'; }

    // ---------------------------------------------------------------- images

    function revokeAll() {
        state.blobs.forEach(function (u) { try { URL.revokeObjectURL(u); } catch (e) { /* ignore */ } });
        state.blobs = [];
        // The hero still's blob is gone too: reload it on the next render.
        var th = $('pkHeroThumb');
        if (th) th.removeAttribute('data-src');
        if (window.ParkingSimple) ParkingSimple.forget();
    }
    function loadImg(container, url) {
        if (!container || !url) return;
        fetch(url).then(function (r) { return r.ok ? r.blob() : null; }).then(function (blob) {
            if (!blob || !blob.size) return;
            var objUrl = URL.createObjectURL(blob);
            state.blobs.push(objUrl);
            var img = document.createElement('img');
            img.src = objUrl;
            img.alt = '';
            // Keep overlay children (the "Arrived · 08:13" pill); only the
            // placeholder text goes.
            var ph = container.querySelector('.pk-ph');
            if (ph) ph.parentNode.removeChild(ph);
            container.insertBefore(img, container.firstChild);
            container.setAttribute('data-full', objUrl);
            container.style.display = '';
        }).catch(function () { /* placeholder stays */ });
    }
    function hydrateImages(root) {
        var nodes = root.querySelectorAll('[data-img]');
        for (var i = 0; i < nodes.length; i++) {
            var el = nodes[i];
            loadImg(el, el.getAttribute('data-img'));
            el.removeAttribute('data-img');
        }
        var boxes = root.querySelectorAll('[data-lightbox]');
        for (var j = 0; j < boxes.length; j++) {
            boxes[j].addEventListener('click', function (ev) {
                ev.stopPropagation();
                var full = ev.currentTarget.getAttribute('data-full');
                if (!full) return;
                $('pkLightboxImg').src = full;
                $('pkLightbox').classList.add('open');
            });
        }
    }

    // ---------------------------------------------------------------- header / hero

    function renderHeader() {
        var st = state.status;
        var badge = $('pkHeaderBadge'), text = $('pkHeaderStatus');
        if (!st || !badge) return;
        text.textContent = !st.enabled ? t('status.off') : (st.running ? t('status.on') : t('parking.status_paused'));
        badge.style.color = st.enabled && st.running ? 'var(--brand-primary)' : (st.enabled ? 'var(--warning)' : '');
    }

    function renderHero(cur) {
        var hero = $('pkHero');
        if (!hero) return;
        drawNew();
        if (!cur || newInterface()) { hero.style.display = 'none'; return; }
        hero.style.display = '';
        var place = placeOf(cur) || t('parking.unknown_place'), level = levelOf(cur);
        $('pkHeroPlace').innerHTML = esc(place) + (level ? ' <span class="pk-level">· ' + esc(level) + '</span>' : '');
        $('pkHeroSub').textContent = fmtDay(cur.startedMs) + ' · ' + fmtTime(cur.startedMs)
            + ' · ' + t('parking.gps_' + gpsQuality(cur).toLowerCase()) + ' · ' + t('parking.sentry_' + (cur.sentryState || 'unknown'))
            + (hasEnergy(cur) ? ' · ' + fmtEnergy(cur) : '');
        $('pkHeroTag').textContent = t('parking.live_tag');
        $('pkHeroDuration').textContent = fmtDur(Date.now() - cur.startedMs);
        $('pkHeroEvents').textContent = String(cur.eventCount || 0);
        $('pkHeroNeighbours').textContent = String(cur.neighbourCount || 0);
        var thumb = $('pkHeroThumb');
        var still = (cur.snapshots && cur.snapshots.arrivedOk) ? '/parking/asset/' + encodeURIComponent(cur.sessionId) + '/arrived_mosaic.jpg' : '';
        // The 45 s refresh keeps a still that is already showing: no flash, no layout jump.
        if (!still || thumb.getAttribute('data-src') !== still || !thumb.querySelector('img')) {
            thumb.style.display = 'none';
            thumb.innerHTML = '';
            thumb.setAttribute('data-src', still);
            if (still) loadImg(thumb, still);
        }
        // blur(): Chrome 58 has no :focus-visible, so a tap would leave the ring on the tile after Back.
        hero.onclick = function () { if (hero.blur) hero.blur(); location.hash = '#/session/' + cur.sessionId; };
        hero.onkeydown = function (e) { if (e.key === 'Enter') { e.preventDefault(); hero.onclick(); } };
        hero.style.cursor = 'pointer';
    }

    // ---------------------------------------------------------------- list

    // One full-width row per session (charging.js session-card idiom): P badge
    // (+ garage level) and sentry chip, the duration, the place, then labelled
    // reading cells and a chevron. Click or Enter opens the session.
    function sessionCard(s, isCurrent) {
        var card = document.createElement('div');
        card.className = 'park-card' + (isCurrent ? ' current' : '');
        card.setAttribute('role', 'link');
        card.setAttribute('tabindex', '0');
        card.onclick = function () { location.hash = '#/session/' + s.sessionId; };
        card.onkeydown = function (e) { if (e.key === 'Enter') { e.preventDefault(); card.onclick(); } };
        var now = Date.now();
        var place = placeOf(s) || t('parking.unknown_place'), level = levelOf(s);
        // The card above says "end time unknown" for these: no duration from a guessed end next to it.
        var guessed = newInterface() && ['recovered', 'superseded', 'disabled'].indexOf(s.endTrigger) >= 0;
        var dur = guessed ? '' : fmtDur((s.endedMs || now) - s.startedMs);
        var events = s.eventCount || 0, neighbours = s.neighbourCount || 0, q = gpsQuality(s);
        var cells = metric('calendar', fmtTime(s.startedMs), t('parking.started'))
            + metric('video', String(events), t('parking.events'), events >= 5 ? 'bad' : (events >= 2 ? 'warn' : (events === 0 ? 'muted' : '')))
            + metric('car', String(neighbours), t('parking.neighbours'), neighbours === 0 ? 'muted' : '')
            + (hasEnergy(s) ? metric('battery', fmtEnergy(s), energyLabel(s), s.energy.charged ? 'good' : '') : '')
            + metric('satellite', gpsText(s), t('parking.gps_label'), q === 'STALE' ? 'warn' : (q === 'UNKNOWN' ? 'muted' : ''));
        card.innerHTML =
            '<div class="park-primary">' +
                '<div class="park-kind-row">' +
                    '<span class="park-chip park-chip--level"' + (level ? ' title="' + esc(level) + '"' : '') + '>' +
                        ICON.level + (level ? '<span>' + esc(level) + '</span>' : '') + '</span>' +
                    sentryChip(s) +
                '</div>' +
                '<div class="park-main-row">' +
                    '<span class="park-duration">' + esc(dur) + '</span>' +
                    (isCurrent ? '<span class="park-live-tag">' + esc(t('parking.live_tag')) + '</span>' : '') +
                '</div>' +
                '<div class="park-place" title="' + esc(place) + '">' + ICON.pin + '<span>' + esc(place) + '</span></div>' +
            '</div>' +
            '<div class="park-metrics">' + cells + '</div>' +
            '<div class="park-actions">' + ICON.chevron + '</div>';
        return card;
    }

    function renderList(sessions, append) {
        var box = $('pkSessions');
        if (newInterface() === 'simple') { box.innerHTML = ''; return; }   // it has rows of its own
        if (!append) box.innerHTML = '';
        var current = state.status && state.status.current ? state.status.current : null;
        var lastDay = append ? box.getAttribute('data-last-day') : null;
        // Date.toLocaleDateString builds a formatter for each row. A render is
        // synchronous, so reuse one with the current locale/time zone for this
        // page only; the next render picks up any locale or zone change.
        var dayFormatter = null;
        if (sessions.length > 1 && typeof Intl !== 'undefined' && typeof Intl.DateTimeFormat === 'function') {
            try { dayFormatter = new Intl.DateTimeFormat(lang(), DAY_FORMAT); }
            catch (e) { /* Older engines: retain the original Date path. */ }
        }
        sessions.forEach(function (s) {
            var day = fmtDay(s.startedMs, dayFormatter);
            if (day !== lastDay) {
                var h = document.createElement('h2');
                h.className = 'day-header';
                h.textContent = day;
                box.appendChild(h);
                lastDay = day;
            }
            var isCur = !!(current && current.sessionId === s.sessionId);
            // The status copy of the open session carries the live energy
            // enrichment the plain list row lacks — render the card from it.
            box.appendChild(sessionCard(isCur ? current : s, isCur));
        });
        box.setAttribute('data-last-day', lastDay || '');
    }

    function showEmpty(kind) {
        var empty = $('pkEmptyState'), enableBtn = $('pkEnableFromEmpty');
        var disabled = state.status && !state.status.enabled;
        $('pkEmptyTitle').textContent = disabled ? t('parking.disabled_title') : t('parking.no_sessions_title');
        $('pkEmptyText').textContent = disabled ? t('parking.disabled_body')
            : (kind === 'range' ? t('parking.no_sessions_range') : t('parking.no_sessions'));
        enableBtn.style.display = disabled ? '' : 'none';
        empty.style.display = 'flex';
    }

    /** The reply was the phone's saved copy, not the car. */
    function fromCopy(r) {
        return !!(r && r.headers && typeof r.headers.get === 'function' && r.headers.get('X-OverDrive-Offline') !== null);
    }

    function rangeFrom() {
        return state.days > 0 ? Date.now() - state.days * 86400000 : 0;
    }

    function loadSessions(append) {
        if (state.loading) return Promise.resolve();
        state.loading = true;
        state.listFailed = false;
        drawNew();
        var req = ++state.listRequest;
        var box = $('pkSessions'), empty = $('pkEmptyState'), more = $('pkMoreBtn');
        if (!append) {
            // Page 1 isn't on screen until this reset read lands (the reconnect handler reloads it then).
            state.listOk = false;
            state.offset = 0;
            state.sessions = [];
            box.innerHTML = '<div class="skeleton skeleton-card"></div><div class="skeleton skeleton-card"></div><div class="skeleton skeleton-card"></div>';
            empty.style.display = 'none';
            more.style.display = 'none';
        }
        var url = '/api/parking/sessions?limit=' + PAGE + '&offset=' + state.offset;
        var from = rangeFrom();
        if (from > 0) url += '&from=' + from;
        var copied = false;
        return fetch(url, { cache: 'no-store' })
            .then(function (r) {
                if (!r.ok) throw new Error('http ' + r.status);
                copied = fromCopy(r);
                return r.json();
            })
            .then(function (d) {
                if (req !== state.listRequest) return;      // a newer filter owns the list
                if (!d || d.success === false || !Array.isArray(d.sessions)) throw new Error('parking list unavailable');
                state.loading = false;
                var list = d.sessions;
                state.total = d.total || 0;
                state.sessions = state.sessions.concat(list);
                renderList(list, append);
                state.offset += list.length;
                if (!append && list.length === 0) {
                    box.innerHTML = '';
                    showEmpty(from > 0 && state.total > 0 ? 'range' : 'none');
                } else {
                    empty.style.display = 'none';
                }
                // The range filter narrows client-visible rows; keep paging while the
                // last page was full (the server total counts ALL sessions).
                more.style.display = (list.length === PAGE) ? 'block' : 'none';
                if (state.detailId != null) paintPager();
                // Rows from the phone's saved copy reload like a failed list (no-store reads never get one today).
                if (!append) state.listOk = !copied;
                else if (copied) state.listOk = false;
                drawNew();
            })
            .catch(function () {
                if (req !== state.listRequest) return;
                state.loading = false;
                drawNew();
                if (append) {
                    // Keep the loaded pages and offset; Load more can retry the same page.
                    toast(t('errors.load_failed'), 'error');
                    return;
                }
                state.listOk = false;
                state.listFailed = true;
                box.innerHTML = '';
                if (!newInterface()) showEmpty('none');   // the new interface says it could not load
            });
    }

    /** Overlapping status reads: a success applies unless a newer success did, a failure only if nothing newer applied. */
    function statusApplies(req, ok) {
        if (ok ? req < (state.statusOk || 0) : req < (state.statusLast || 0)) return false;
        if (ok) state.statusOk = req;
        state.statusFailed = !ok;
        if (req > (state.statusLast || 0)) state.statusLast = req;
        return true;
    }

    function showList() {
        state.detailRequest++;
        state.detailId = null;
        $('pkListView').classList.remove('hidden');
        var detail = $('pkDetailView');
        detail.classList.remove('active');
        detail.innerHTML = '';
        state.detail = null;
        revokeAll();
        drawNew();
        var statusReq = state.statusRequest = (state.statusRequest || 0) + 1;
        fetch('/api/parking/status', { cache: 'no-store' }).then(function (r) { return r.json(); }).then(function (st) {
            if (!st || st.success === false) throw new Error('parking status unavailable');
            if (!statusApplies(statusReq, true)) return;
            state.status = st;
            renderHeader();
            renderHero(st.current || null);
            if (window.ParkingSettings) ParkingSettings.paint(st.config, st);
            loadSessions(false);
        }).catch(function () {
            if (!statusApplies(statusReq, false)) return;
            renderHero(null);
            loadSessions(false);
        });
    }

    /** Header, hero and the settings card from a fresh status, leaving the list as it is. */
    function refreshStatusView() {
        var statusReq = state.statusRequest = (state.statusRequest || 0) + 1;
        fetch('/api/parking/status', { cache: 'no-store' }).then(function (r) { return r.json(); }).then(function (st) {
            if (!st || st.success === false || !statusApplies(statusReq, true)) return;
            state.status = st;
            renderHeader();
            renderHero(st.current || null);
            if (window.ParkingSettings) ParkingSettings.paint(st.config, st);
        }).catch(function () { /* keep the last render */ });
    }

    // ---------------------------------------------------------------- detail

    function showDetail(id) {
        var req = ++state.detailRequest;
        state.detailId = id;
        $('pkListView').classList.add('hidden');
        var view = $('pkDetailView');
        view.classList.add('active');
        view.innerHTML = '<div class="skeleton skeleton-card" style="height:120px;"></div>';
        revokeAll();
        try { window.scrollTo(0, 0); } catch (e) { /* ignore */ }
        fetch('/api/parking/sessions/' + encodeURIComponent(id), { cache: 'no-store' })
            .then(function (r) { if (!r.ok) throw new Error('http ' + r.status); return r.json(); })
            .then(function (d) { if (req === state.detailRequest) { state.detail = d; renderDetail(d); } })
            .catch(function (e) {
                if (req !== state.detailRequest) return;
                if (newInterface()) {
                    view.innerHTML = detailHeader(null) + ParkingSimple.detailFailed(e && e.message === 'http 404');
                    $('pkDetailRetry').addEventListener('click', route);
                    return;
                }
                view.innerHTML = detailHeader(null) + '<div class="empty-state"><div class="empty-title">' + esc(t('parking.no_sessions_title')) + '</div></div>';
                hydrateImages(view);
            });
        // A detail opened by link still pages through the list it belongs to.
        if (!state.sessions.length && !state.loading) loadSessions(false);
        if (!state.status) {
            fetch('/api/parking/status', { cache: 'no-store' }).then(function (r) { return r.json(); })
                .then(function (st) { state.status = st; renderHeader(); }).catch(function () { /* ignore */ });
        }
    }

    function sessionIndex(id) {
        for (var i = 0; i < state.sessions.length; i++) {
            if (String(state.sessions[i].sessionId) === String(id)) return i;
        }
        return -1;
    }

    function moreSessions() {
        var more = $('pkMoreBtn');
        return !!more && more.style.display !== 'none';
    }

    // Previous / next follow the list's order, loading the next page at its end.
    function paintPager() {
        var prev = $('pkPrevSession'), next = $('pkNextSession');
        if (!prev || !next) return;
        var i = sessionIndex(state.detailId);
        prev.disabled = state.navLoading || i <= 0;
        next.disabled = state.navLoading || i < 0 || (i + 1 >= state.sessions.length && !moreSessions());
    }

    function navigateSession(step) {
        var id = state.detailId, i = sessionIndex(id);
        if (i < 0 || state.navLoading) return;
        var target = state.sessions[i + step];
        if (target) {
            location.hash = '#/session/' + encodeURIComponent(target.sessionId);
            return;
        }
        if (step < 0 || !moreSessions()) return;
        state.navLoading = true;
        paintPager();
        loadSessions(true).then(function () {
            state.navLoading = false;
            if (String(state.detailId) !== String(id)) return;
            var following = state.sessions[i + 1];
            if (following) location.hash = '#/session/' + encodeURIComponent(following.sessionId);
            else paintPager();
        });
    }

    function detailHeader(s) {
        var actions = '', simple = newInterface() === 'simple';
        if (s) {
            actions += '<span class="detail-pager">' +
                '<button type="button" class="detail-back-btn detail-pager-btn" id="pkPrevSession" disabled>' + ICON.prev + esc(t('common.nav_previous')) + '</button>' +
                '<button type="button" class="detail-back-btn detail-pager-btn detail-pager-next" id="pkNextSession" disabled>' + esc(t('common.nav_next')) + ICON.next + '</button>' +
            '</span>';
        }
        if (s && !simple) {
            var maps = mapsUrl(s);
            if (maps) actions += '<a class="detail-back-btn" target="_blank" rel="noopener" href="' + esc(maps) + '">' + ICON.map + esc(t('parking.map')) + '</a>';
            actions += '<a class="detail-back-btn" href="events.html?filter=sentry&parkingSessionId=' + encodeURIComponent(s.sessionId) + '">' + ICON.video + esc(t('parking.open_events')) + '</a>';
            var tlStart = Number(s.startedMs), tlEnd = Number(s.endedMs);
            if (isFinite(tlStart) && tlStart > 0) actions += '<a class="detail-back-btn" href="events.html?view=timeline&t=' + tlStart + (isFinite(tlEnd) && tlEnd > tlStart ? '&end=' + tlEnd : '') + '">' +
                '<svg aria-hidden="true" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/></svg>' + esc(t('tlview.watchSession')) + '</a>';
        }
        return '<div class="detail-header">' +
            '<a class="detail-back-btn" href="#/">' + ICON.back + esc(t(simple ? 'common.back' : 'parking.back')) + '</a>' +
            '<div class="detail-actions">' + actions + '</div>' +
        '</div>';
    }

    function stat(value, label, small) {
        return '<div class="detail-stat"><div class="detail-stat-value' + (small ? ' small' : '') + '">' + esc(value) + '</div><div class="detail-stat-label">' + esc(label) + '</div></div>';
    }

    function renderDetail(d) {
        var s = d.session, view = $('pkDetailView');
        var now = Date.now();
        var place = placeOf(s) || t('parking.unknown_place'), level = levelOf(s);
        var html = detailHeader(s) + (newInterface() === 'simple' ? ParkingSimple.detail(d) :
            '<div class="detail-summary">' +
                '<div class="detail-title">' + esc(place) + (level ? ' <span class="pk-level">· ' + esc(level) + '</span>' : '') + '</div>' +
                '<div class="detail-subtitle">' + esc(fmtDate(s.startedMs)) + ' · ' + esc(fmtTime(s.startedMs)) +
                    (s.endedMs ? ' – ' + esc(fmtTime(s.endedMs)) : ' · ' + esc(t('parking.now_parked'))) + '</div>' +
                '<div class="detail-summary-grid">' +
                    stat(fmtDur((s.endedMs || now) - s.startedMs), t('parking.duration')) +
                    (hasEnergy(s) ? stat(fmtEnergy(s), energyLabel(s), true) : '') +
                    stat(String(s.eventCount || 0), t('parking.events')) +
                    stat(String((d.neighbours || []).length), t('parking.neighbours')) +
                    stat(gpsShort(gpsQuality(s)), t('parking.gps_label'), true) +
                    stat(t('parking.sentry_' + (s.sentryState || 'unknown')), t('parking.sentry_label'), true) +
                    (s.endTrigger ? stat(triggerLabel(s.endTrigger), t('parking.trigger'), true) : '') +
                '</div>' +
            '</div>' +
            stillsCard(s, d.assets || {}) +
            signageCard(s) +
            neighboursCard(s, d.neighbours || []) +
            eventsCard(d.events || [])) +
            (!s.open ? '<button class="detail-delete-btn" id="pkDeleteBtn">' + ICON.trash + esc(t(newInterface() === 'simple' ? 'parking.simple.delete' : 'parking.delete')) + '</button>' : '');
        view.innerHTML = html;
        hydrateImages(view);
        $('pkPrevSession').addEventListener('click', function () { navigateSession(-1); });
        $('pkNextSession').addEventListener('click', function () { navigateSession(1); });
        paintPager();
        var del = $('pkDeleteBtn');
        if (del) del.addEventListener('click', function () { deleteSession(s.sessionId); });
        bindReadAgain(s);
        if (window.ParkingSimple) ParkingSimple.bindDetail(d);
    }

    /** The open parking again, after a change of interface, language or clock. */
    function redrawDetail() {
        var d = state.detail;
        if (state.detailId == null || !d || String(d.session.sessionId) !== String(state.detailId)) return;
        revokeAll();
        renderDetail(d);
    }

    function bindReadAgain(s) {
        var rr = $('pkReadAgainBtn');
        if (rr) rr.addEventListener('click', function () { requeueSignage(s.sessionId); });
    }

    function cardShell(title, icon, body, right, id) {
        return '<div class="summary-card"' + (id ? ' id="' + id + '"' : '') + '><div class="pk-card-title"><div class="card-title">' + ICON[icon] + '<span>' + esc(title) + '</span></div>' +
            (right || '') + '</div>' + body + '</div>';
    }

    function stillsCard(s, assets) {
        var groups = ['arrived', 'returned'].filter(function (p) { return assets[p]; });
        var body;
        if (!groups.length) {
            body = '<div class="pk-muted">' + esc(t('parking.no_stills')) + '</div>';
        } else {
            body = '<div class="pk-stills">' + groups.map(function (p) {
                var a = assets[p];
                var main = a.mosaic || a.front || a.right || a.rear || a.left;
                var when = p === 'arrived' ? (s.snapshots && s.snapshots.arrivedMs) : (s.snapshots && s.snapshots.returnedMs);
                var tiles = ['front', 'right', 'rear', 'left'].filter(function (k) { return a[k]; }).map(function (k) {
                    return '<div class="pk-tile" data-lightbox data-img="' + esc(a[k]) + '" title="' + esc(t('parking.side_' + k)) + '"></div>';
                }).join('');
                return '<div><div class="pk-still" data-lightbox data-img="' + esc(main) + '">' +
                        '<span class="pk-still-label">' + esc(t('parking.' + p)) + (when ? ' · ' + esc(fmtTime(when)) : '') + '</span></div>' +
                        (tiles ? '<div class="pk-tiles">' + tiles + '</div>' : '') + '</div>';
            }).join('') + '</div>';
        }
        return cardShell(t('parking.stills'), 'camera', body);
    }

    function signageCard(s) {
        var st = s.signageState || 'pending';
        var found = st === 'done' && s.signage && s.signage.found;
        var reading = st === 'pending' && String(state.readingId) === String(s.sessionId);
        var body;
        var canRead = state.status && state.status.running && state.status.signageModels;
        if (newInterface() === 'simple') return ParkingSimple.signs(s, reading ? 'reading' : found ? 'found' : st === 'done' ? 'none' : st, canRead && !reading);
        if (reading) {
            return cardShell(t('parking.signage'), 'level',
                '<div class="pk-muted">' + esc(t('parking.signage_reading')) + '</div>', tag(t('parking.signage_state_reading'), ''), 'pkSignageCard');
        }
        if (found) {
            var ev = (s.signage.evidence || []).slice(0, 4).map(function (e) { return '“' + esc(e.text) + '”'; }).join(', ');
            body = '<div class="pk-signage-value">' + esc(signageLabel(s.signage)) + '</div>' +
                   '<div class="pk-muted">' + esc(t('parking.signage_confidence', { p: Math.round((s.signage.confidence || 0) * 100) })) + '</div>' +
                   (ev ? '<div class="pk-signage-evidence">' + ev + '</div>' : '');
        } else {
            body = '<div class="pk-muted">' + esc(t('parking.signage_' + (st === 'done' ? 'none' : st))) + '</div>';
        }
        if (canRead) body += '<button class="load-more-btn" id="pkReadAgainBtn" style="margin-top:12px;">' + esc(t('parking.read_again')) + '</button>';
        var right = tag(found ? signageLabel(s.signage) : t('parking.signage_state_' + st), found ? 'good' : '');
        return cardShell(t('parking.signage'), 'level', body, right, 'pkSignageCard');
    }

    function classLabel(g) {
        switch ((g || '').toUpperCase()) {
            case 'VEHICLE': return t('parking.vehicle');
            case 'BIKE': return t('parking.bike');
            case 'PERSON': return t('parking.person');
            case 'ANIMAL': return t('parking.animal');
            default: return g || '';
        }
    }
    function clipLink(name) {
        if (!validClipFilename(name)) return '';
        return ' · <a href="events.html?file=' + encodeURIComponent(name) + '" data-parking-clip="' + esc(name) + '">' + esc(t('parking.clip')) + '</a>';
    }

    function validClipFilename(name) {
        return typeof name === 'string' && name.length <= 255 &&
            /^[A-Za-z0-9][A-Za-z0-9_.-]{0,250}\.mp4$/i.test(name);
    }

    function playClip(filename) {
        if (!validClipFilename(filename)) {
            toast(t('parking.clip_unavailable'), 'error');
            return;
        }
        var shown = state.detail || state.last;
        var recordings = shown && shown.events ? shown.events : [];
        var recording = null;
        for (var i = 0; i < recordings.length; i++) {
            if (recordings[i] && recordings[i].filename === filename) {
                recording = recordings[i];
                break;
            }
        }
        // Neighbour clips can be older/un-stamped recordings absent from the
        // session's Sentry query. The legacy filename route still streams them.
        if (!recording) {
            recording = {
                filename: filename,
                videoUrl: '/video/' + filename,
                eventUrl: '/api/events/' + filename,
                dateFormatted: '', timeFormatted: '', sizeFormatted: '', watched: true
            };
        }
        if (!window.BYD || !BYD.events || typeof BYD.events.playExternalRecording !== 'function' ||
                !BYD.events.playExternalRecording(recording)) {
            toast(t('parking.clip_unavailable'), 'error');
        }
    }
    function neighbourRow(n, sessionId) {
        var status = (n.status || '').toLowerCase();
        var cls = (status === 'departed' || status === 'left_unknown') ? 'warn' : (status === 'arrived' ? 'good' : '');
        var times = [];
        if (n.arrivedMs) times.push(esc(t('parking.arrived_at', { t: fmtTime(n.arrivedMs) })) + clipLink(n.arrivalEvent));
        if (n.departedMs) times.push(esc(t('parking.left_at', { t: fmtTime(n.departedMs) })) + clipLink(n.departureEvent));
        if (!n.arrivedMs && !n.departedMs && n.lastSeenMs) times.push(esc(t('parking.last_seen', { t: fmtTime(n.lastSeenMs) })) + clipLink(n.arrivalEvent));
        var frames = (n.frames || []).map(function (f) {
            var side = { front: 1, right: 1, rear: 1, left: 1 }[f.side] ? t('parking.side_' + f.side) : '';
            return '<div class="pk-frame" data-lightbox data-img="/parking/asset/' + encodeURIComponent(sessionId) + '/' + encodeURIComponent(f.name) + '" title="' + esc(side) + '"></div>';
        }).join('');
        var kind = n.kind === 'CLOSE_PASS' ? t('parking.kind_close_pass') : classLabel(n.classGroup);
        return '<div class="pk-neigh">' +
            '<div class="pk-neigh-head"><span class="pk-neigh-kind">' + esc(kind) + (n.confirmed === false ? ' ' + tag(t('parking.unconfirmed')) : '') + '</span>' +
            tag(t('parking.status_' + status), cls) + '</div>' +
            (times.length ? '<div class="pk-neigh-times">' + times.join('<br>') + '</div>' : '') +
            (frames ? '<div class="pk-frames">' + frames + '</div>' : '') +
        '</div>';
    }
    function neighbourLanes(s, list) {
        return '<div class="pk-lanes">' + ['front', 'right', 'rear', 'left'].map(function (side, idx) {
            var rows = list.filter(function (n) { return n.side === idx; });
            if (!rows.length) return '';
            rows.sort(function (a, b) { return (a.firstSeenMs || 0) - (b.firstSeenMs || 0); });
            return '<div class="pk-lane"><div class="pk-lane-title"><span>' + esc(t('parking.side_' + side)) + '</span><span class="n">' + rows.length + '</span></div>' +
                rows.map(function (n) { return neighbourRow(n, s.sessionId); }).join('') + '</div>';
        }).join('') + '</div>';
    }
    function neighboursCard(s, list) {
        var body = list.length ? neighbourLanes(s, list) : '<div class="pk-muted">' + esc(t('parking.no_neighbours')) + '</div>';
        return cardShell(t('parking.neighbours'), 'car', body, list.length ? tag(String(list.length), 'good') : '');
    }

    function countGlyph(icon, label, n) {
        return '<span class="pk-ev-count">' + ICON[icon].replace('aria-hidden="true"', 'role="img" aria-label="' + esc(label) + '"') + esc(String(n)) + '</span>';
    }
    function eventsCard(events) {
        var body;
        if (!events.length) {
            body = '<div class="pk-muted">' + esc(t('parking.no_events')) + '</div>';
        } else {
            body = events.map(function (r) {
                var thumb = r.heroThumbnailUrl || r.thumbnailUrl || '';
                // Stored severity code shown with the Events page labels; an unknown code shows as is.
                var sevKey = { CRITICAL: 'events.severity_critical', ALERT: 'events.severity_alert', NOTICE: 'events.severity_notice' }[r.peakSeverity];
                var sevText = sevKey ? t(sevKey) : r.peakSeverity;
                var sev = r.peakSeverity ? tag(sevText !== sevKey ? sevText : r.peakSeverity, r.peakSeverity === 'CRITICAL' ? 'bad' : 'warn') : '';
                // Detection counts: SVG glyph named for screen readers (no emoji icons) + number.
                var counts = [];
                if (r.personCount) counts.push(countGlyph('person', t('parking.person'), r.personCount));
                if (r.vehicleCount) counts.push(countGlyph('car', t('parking.vehicle'), r.vehicleCount));
                if (r.bikeCount) counts.push(countGlyph('bike', t('parking.bike'), r.bikeCount));
                if (r.animalCount) counts.push(countGlyph('paw', t('parking.animal'), r.animalCount));
                var cams = r.cameras ? String(r.cameras).split(',').map(function (c) { return t('parking.side_' + c); }).join(' · ') : '';
                return '<a class="pk-event" href="events.html?file=' + encodeURIComponent(r.filename || '') + '" data-parking-clip="' + esc(r.filename || '') + '">' +
                    '<div class="pk-ev-thumb"' + (thumb ? ' data-img="' + esc(thumb) + '"' : '') + '></div>' +
                    '<div class="pk-ev-main"><div class="pk-ev-title">' + esc(fmtTime(r.timestamp)) + sev + '</div>' +
                    '<div class="pk-ev-sub">' + counts.join('') + (cams ? (counts.length ? '· ' : '') + esc(cams) : '') + '</div></div></a>';
            }).join('');
        }
        return cardShell(t('parking.events'), 'video', body, events.length ? tag(String(events.length), 'good') : '');
    }

    // ---------------------------------------------------------------- actions

    function deleteSession(id) {
        if (newInterface() === 'simple') {
            ParkingSimple.askDelete().then(function (yes) { if (yes) sendDelete(id); });
        } else if (confirm(t('parking.delete_confirm'))) {
            sendDelete(id);
        }
    }
    function sendDelete(id) {
        fetch('/api/parking/sessions/' + encodeURIComponent(id), { method: 'DELETE' })
            .then(function (r) { return r.json(); })
            .then(function (d) {
                if (d && d.success) { toast(t(newInterface() === 'simple' ? 'parking.simple.deleted' : 'parking.deleted'), 'success'); location.hash = '#/'; }
                else toast(t('parking.delete_failed'), 'error');
            }).catch(function () { toast(t('parking.delete_failed'), 'error'); });
    }
    function requeueSignage(id) {
        fetch('/api/parking/sessions/' + encodeURIComponent(id) + '/signage', { method: 'POST' })
            .then(function (r) { return r.json(); })
            .then(function (d) {
                toast(d && d.success ? t('parking.requeued') : t('parking.requeue_failed'), d && d.success ? 'success' : 'error');
                if (!(d && d.success)) return;
                state.readingId = id;
                var card = $('pkSignageCard');
                if (card && state.detail && state.detail.session && String(state.detail.session.sessionId) === String(id)) {
                    state.detail.session.signageState = 'pending';
                    card.outerHTML = signageCard(state.detail.session);
                }
                pollSignage(id, Date.now());
            })
            .catch(function () { toast(t('parking.requeue_failed'), 'error'); });
    }

    // A read takes from seconds to a minute or two (sentry clips defer it): follow it to its result.
    function pollSignage(id, since) {
        setTimeout(function () {
            if (String(state.readingId) !== String(id)) return;
            fetch('/api/parking/sessions/' + encodeURIComponent(id), { cache: 'no-store' })
                .then(function (r) { if (!r.ok) throw new Error('http ' + r.status); return r.json(); })
                .then(function (d) {
                    if (String(state.readingId) !== String(id)) return;
                    var pending = d && d.session && d.session.signageState === 'pending';
                    if (pending && Date.now() - since < 180000) { pollSignage(id, since); return; }
                    state.readingId = null;
                    var i = sessionIndex(id);
                    if (i >= 0 && d && d.session) state.sessions[i] = d.session;
                    if (String(state.detailId) === String(id) && /^#\/session\//.test(location.hash || '')) {
                        state.detail = d;
                        revokeAll();
                        renderDetail(d);
                    }
                })
                .catch(function () {
                    if (Date.now() - since < 180000) pollSignage(id, since);
                    else state.readingId = null;
                });
        }, 3000);
    }
    function selectTab(id) {
        var btn = document.querySelector('.bottom-tabs [data-tab-target="' + id + '"]');
        if (btn) btn.click();
    }

    // ---------------------------------------------------------------- routing

    function route() {
        var modal = $('videoModal');
        if (modal && modal.classList.contains('active') && window.BYD && BYD.events) {
            BYD.events.closeVideo();
        }
        // A question about the page being left is a No.
        if (BYD.utils._modalStack && BYD.utils._modalStack.length) BYD.utils._dismissTopModal(false);
        var m = /^#\/session\/([A-Za-z0-9_\-]+)/.exec(location.hash || '');
        if (m) showDetail(m[1]); else showList();
    }

    // Header, hero and settings refresh; the list reloads page 1 (day filter kept) only if it failed or is
    // still loading, so loaded pages and the scroll stay. Not on a detail, which scrolls to the top, nor under
    // an open clip or photo, nor while a settings number is typed. While hidden: on the next return, once.
    var reconnectDeferred = false;
    function onReconnect() {
        if (document.hidden) {
            if (reconnectDeferred) return;
            reconnectDeferred = true;
            document.addEventListener('visibilitychange', function shown() {
                if (document.hidden) return;
                document.removeEventListener('visibilitychange', shown);
                reconnectDeferred = false;
                onReconnect();
            });
            return;
        }
        if (/^#\/session\//.test(location.hash || '')) return;
        var modal = $('videoModal'), box = $('pkLightbox'), focused = document.activeElement;
        if ((modal && modal.classList.contains('active')) || (box && box.classList.contains('open'))) return;
        if (focused && /^parking/.test(focused.id || '')) return;
        refreshStatusView();
        if (!state.listOk) {
            // A page-1 read still on its way from the outage is dropped (its reply is ignored) so this one runs.
            if (state.loading) {
                state.listRequest++;
                state.loading = false;
            }
            loadSessions(false);
        }
        if (window.ParkingSettings) ParkingSettings.loadGeocoding();
    }

    function bindClips(view) {
        if (!view || view._parkingClipHandler) return;
        view.addEventListener('click', function (e) {
            var target = e.target;
            while (target && target !== view && !(target.getAttribute && target.getAttribute('data-parking-clip'))) {
                target = target.parentNode;
            }
            if (!target || target === view) return;
            // The car app opens events.html?file= in its native player; let the link through.
            if (typeof window.AndroidBridge !== 'undefined'
                    || document.documentElement.getAttribute('data-android-embed') === '1') return;
            e.preventDefault();
            e.stopPropagation();
            playClip(target.getAttribute('data-parking-clip'));
        });
        view._parkingClipHandler = true;
    }

    /** Page 1 again, dropping a read under way. */
    function reloadSessions() {
        if (state.loading) {
            state.listRequest++;
            state.loading = false;
        }
        return loadSessions(false);
    }

    window.Parking = {
        // What parking-simple.js draws from.
        shared: {
            state: state, t: t, esc: esc, fmtDur: fmtDur, fmtTime: fmtTime, fmtDay: fmtDay, levelOf: levelOf, hasEnergy: hasEnergy,
            mapsUrl: mapsUrl, fmtEnergy: fmtEnergy, energyLabel: energyLabel, gpsText: gpsText, triggerLabel: triggerLabel, neighbourLanes: neighbourLanes,
            signageCard: signageCard, bindReadAgain: bindReadAgain, redrawDetail: redrawDetail, hydrateImages: hydrateImages, renderHero: renderHero, reload: reloadSessions, retry: showList, moreSessions: moreSessions
        },
        init: function () {
            if (window.BYD && BYD.events && typeof BYD.events.initPlayer === 'function') {
                BYD.events.initPlayer();
            }
            bindClips($('pkDetailView'));
            bindClips($('pkStrip'));
            if (window.ParkingSimple) ParkingSimple.init();
            window.addEventListener('hashchange', route);
            document.addEventListener('keydown', function (e) { if (e.key === 'Escape') Parking.closeLightbox(); });
            // Head unit 12/24-hour switch changed: redraw the hero; cards (blob thumbnails) pick it up on next load.
            window.addEventListener('byd:clock-changed', function () {
                if (state.status && !/^#\/session\//.test(location.hash || '')) renderHero(state.status.current || null);
            });
            // Switching bottom tabs while in the detail drill-in returns to the list.
            document.addEventListener('ot-tabs:active-changed', function () {
                if ($('pkDetailView').classList.contains('active')) location.hash = '#/';
            });
            if (window.ParkingSettings) {
                ParkingSettings.onSaved = function (cfg) {
                    if (!state.status) state.status = {};
                    state.status.enabled = !!cfg.enabled;
                    state.status.config = cfg;
                    renderHeader();
                    // `running` flips asynchronously in the daemon; re-read shortly.
                    if (window.ParkingSimple) ParkingSimple.settling(true);
                    setTimeout(function () {
                        fetch('/api/parking/status', { cache: 'no-store' }).then(function (r) { return r.json(); })
                            .then(function (st) { if (!st || st.success === false) return; state.status = st; renderHeader(); if ($('pkEmptyState').style.display !== 'none') showEmpty('none'); })
                            .catch(function () { /* ignore */ })
                            .then(function () { if (window.ParkingSimple) ParkingSimple.settling(false); });
                    }, 600);
                };
                ParkingSettings.loadGeocoding();
            }
            route();
            // Keep the hero fresh on a page left open (duration ticking, live
            // SoC while charging). List view only: the detail view re-fetches
            // on navigation, and re-rendering it would churn its blob images.
            setInterval(function () {
                if (document.hidden) return;
                if (/^#\/session\//.test(location.hash || '')) return;
                var before = window.ParkingSettings && ParkingSettings.config;
                fetch('/api/parking/status', { cache: 'no-store' })
                    .then(function (r) { return r.json(); })
                    .then(function (st) {
                        if (!st || st.success === false) return;   // an error reply is not "off"
                        state.status = st;
                        state.statusFailed = false;
                        renderHeader();
                        renderHero(st.current || null);
                        // The settings still wait for a first read. In the new interface they sit under the card: they
                        // also follow a change made elsewhere, unless one was saved here meanwhile or is being typed.
                        if (window.ParkingSettings && (!ParkingSettings.config || (newInterface() && ParkingSettings.config === before
                                && !/^parking(EndTrigger|RetentionDays|StorageCapMb)$/.test((document.activeElement || {}).id)))) ParkingSettings.paint(st.config, st);
                    })
                    .catch(function () { /* server sleeps while parked (onOnly) — keep the last render */ });
            }, 45000);
            if (window.BYD && BYD.offline && typeof BYD.offline.onReconnect === 'function') {
                BYD.offline.onReconnect(onReconnect);
            }
        },
        playClip: playClip,
        quickFilter: function (days, btn) {
            // A different range supersedes the pending list read (including Load more).
            // Its response must not populate the new range or clear its loading flag.
            if (state.loading && days !== state.days) {
                state.listRequest++;
                state.loading = false;
            }
            state.days = days;
            var tabs = document.querySelectorAll('.filter-tab');
            for (var i = 0; i < tabs.length; i++) tabs[i].classList.remove('active');
            if (btn) btn.classList.add('active');
            loadSessions(false);
        },
        loadMore: function () { loadSessions(true); },
        enableFromEmptyState: function () {
            if (window.ParkingSettings) {
                ParkingSettings.save('enabled', true).then(function () { selectTab('settings'); showEmpty('none'); });
            }
        },
        closeLightbox: function () { $('pkLightbox').classList.remove('open'); }
    };
})();
