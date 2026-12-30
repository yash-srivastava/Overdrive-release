/**
 * New interface of the Parking page (#1944): the parking under way (where the car is) or the last one (what happened
 * meanwhile), then the earlier ones. parking.js reads the data and calls draw() when some of it changed.
 * Nothing here runs in classic. Chrome 58: no optional chaining, no flex gap.
 */
(function () {
    'use strict';
    const P = window.Parking.shared, state = P.state, esc = P.esc;
    const CHEVRON = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 18 6-6-6-6"/></svg>';
    const PLAY = '<i class="pk-play" aria-hidden="true"><svg viewBox="0 0 24 24" fill="currentColor"><path d="M7 4l13 8-13 8z"/></svg></i>';
    const SHIELD = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/></svg>';
    const SEVERITY = { CRITICAL: 0, ALERT: 1, NOTICE: 2 };
    let queued = false, isSimple = false, classicDays = 30, busy = false, settling = false, listKey = null;
    let detail = null, detailKey = null, map = null, mapKey = '';

    const $ = (id) => document.getElementById(id);
    const mode = () => document.documentElement.getAttribute('data-od-ui');
    const ts = (key, vars) => BYD.i18n.t('parking.simple.' + key, vars);
    const show = (id, on) => $(id).classList.toggle('ts-off', !on);

    /** plural() has no English fallback for a language the sheets have not reached yet; t() has. */
    function count(key, n) {
        const text = BYD.i18n.plural('parking.simple.' + key, n);
        return text === 'parking.simple.' + key ? ts(key + (n === 1 ? '.one' : '.other'), { count: n }) : text;
    }

    /** Facts on one line: it breaks between two, never inside a figure, and in Arabic and Hebrew they do not run together. */
    const facts = (list) => list.filter(Boolean).map((f) => '<bdi>' + esc(f) + '</bdi>').join(' · ');

    /** Only what changed: a redraw would drop the keyboard focus, a tap under way and the photos. */
    function html(id, text) {
        const el = $(id);
        if (el._html === text) return false;
        el.innerHTML = el._html = text;
        return true;
    }

    function draw() {
        if (queued || !mode()) return;
        queued = true;
        Promise.resolve().then(() => { queued = false; render(); });
    }

    // ---------------------------------------------------------------- what may be said of one parking

    /** Closed by a repair, or by turning the history off: that time is not when the driver came back. */
    const endKnown = (s) => !!s.endedMs && ['recovered', 'superseded', 'disabled'].indexOf(s.endTrigger) < 0;
    const hasFix = (s) => !!(s.gps && s.gps.lat != null && s.gps.lng != null);
    const named = (s) => s.safeZone || (s.place && (s.place.short || s.place.displayName));
    const place = (s) => named(s) || (hasFix(s) ? ts('unnamed') : P.t('parking.unknown_place'));

    function day(ms) {
        const midnight = new Date(), at = new Date(ms).setHours(0, 0, 0, 0);
        midnight.setHours(0, 0, 0, 0);
        if (at === midnight.getTime()) return P.t('tlview.today');
        midnight.setDate(midnight.getDate() - 1);
        return at === midnight.getTime() ? P.t('tlview.yesterday') : P.fmtDay(ms);
    }

    // The head unit's clock was not set yet: no date and no duration to show.
    const dayOf = (s) => (s.clockUntrusted ? ts('date_unknown') : day(s.startedMs));
    const times = (s) => (s.clockUntrusted ? '' : P.fmtTime(s.startedMs) + (endKnown(s) ? ' – ' + P.fmtTime(s.endedMs) : ''));
    const duration = (s) => (s.clockUntrusted || !(s.open || endKnown(s)) ? '' : P.fmtDur((s.endedMs || Date.now()) - s.startedMs));

    /**
     * No event only means a quiet car when Sentry was watching. "Waiting for the lock" becomes "armed" once Sentry
     * has seen something of the parking; left as it is, the car may have stayed unlocked and unwatched: not known.
     */
    function sentry(s, n) {
        const at = s.sentryState || 'unknown';
        if (n > 0) return { kind: 'event', title: count('sentry_events', n), row: count('events', n) };
        if (at === 'armed') return { kind: 'quiet', title: ts('no_sentry_events'), row: ts('no_events') };
        if (at === 'unknown') return { kind: 'off', title: ts('no_sentry_info'), row: '' };
        const why = ts('when_parked', { state: P.t('parking.sentry_' + at) });
        if (at === 'lock_wait') return { kind: 'off', title: ts('no_sentry_info'), row: '', why: why };
        return { kind: 'off', title: ts('not_watching'), row: P.t('parking.sentry_' + at), why: why };
    }

    /** Percent only, and only a change the gauge really showed; the energy is one tap away. */
    function battery(s) {
        const e = s.energy, change = P.hasEnergy(s) && e.socDelta ? Math.abs(e.socDelta) : 0;
        if (change < 0.5 || (e.socDelta > 0 && !e.charged)) return null;
        return { charged: !!e.charged, value: (e.charged ? '+' : '') + BYD.units.num(change, change % 1 ? 1 : 0) + '%' };
    }

    // ---------------------------------------------------------------- blocks

    function render() {
        if (!mode() || !$('pkNote') || state.detailId != null) return;
        const st = state.status, last = (st && (st.current || st.latest)) || null;
        settings(st);
        note(st, last);
        lastCard(last);
        if (!isSimple) return;
        // Another parking began or ended since the list was read: its row is missing or still open.
        const key = last ? last.sessionId + !!last.open : '';
        if (st && key !== listKey) {
            const known = listKey !== null;
            listKey = key;
            if (known && !state.loading) P.reload();
        }
        rows(last);
        first(st, last);
    }

    /** Nothing is shown as a setting before the car has said it. */
    function settings(st) {
        const cfg = ParkingSettings.config, card = $('pkSettingsCard').classList;
        card.toggle('is-read', !!cfg);
        card.toggle('is-off', !!cfg && !cfg.enabled);
        card.toggle('no-geo', !ParkingSettings.geocoding);
        card.toggle('no-models', !st || st.signageModels !== true);
        const geo = ParkingSettings.geocoding || {};
        $('pkGeoHint').textContent = ts(geo.enabled && !geo.allowOnline ? 'addresses_local' : 'addresses_desc');
    }

    /** What stops the page, with the button that fixes it. */
    function note(st, last) {
        const geo = ParkingSettings.geocoding, unnamed = (s) => s && hasFix(s) && !named(s);
        const failed = state.listFailed || (state.statusFailed && !st);
        const key = failed ? 'load_failed' : !st ? '' : !st.enabled ? (last ? 'off' : '')
            : st.running === false && !settling ? 'not_running'
                // Asked once: either answer is a choice of its own for parking.
                : geo && geo.inherited && !geo.enabled && [last].concat(state.sessions).some(unnamed) ? 'no_address' : '';
        show('pkNote', !!key);
        if (!key) return;
        const yes = $('pkNoteBtn'), no = $('pkNoteNo');
        $('pkNoteText').textContent = ts(key);
        yes.textContent = key === 'off' ? ts('turn_on') : key === 'no_address' ? ts('addresses') : P.t('common.retry');
        yes.disabled = no.disabled = busy;
        yes.onclick = () => {
            if (key === 'off') turnOn();
            else if (key === 'no_address') write(() => ParkingSettings.saveGeocoding('enabled', true, true));
            else P.retry();
        };
        show('pkNoteNo', key === 'no_address');
        no.textContent = P.t('genai.not_now');
        no.onclick = () => write(() => ParkingSettings.saveGeocoding('enabled', false));
    }

    /** One write at a time; the settings script says how it went and shows what the car kept. */
    function write(send) {
        if (busy) return;
        busy = true;
        draw();
        const done = () => { busy = false; draw(); };
        send().then(done, done);
    }

    const turnOn = () => write(() => ParkingSettings.save('enabled', true));

    /** Where the car is while it is parked; what happened once the driver is back. */
    function lastCard(s) {
        show('pkLast', !!s);
        drawMap(s);
        if (!s) return;
        const d = readDetail(s), n = Math.max(s.eventCount || 0, d ? d.events.length : 0);
        const saw = sentry(s, n), used = battery(s), level = P.levelOf(s), live = !!s.open;
        const where = '<span class="pk-location">' + facts([place(s), level]) + '</span>';
        $('pkLast').classList.toggle('is-live', live);
        $('pkLastBtn').onclick = () => { location.hash = '#/session/' + encodeURIComponent(s.sessionId); };
        if (live) {
            const today = !s.clockUntrusted && day(s.startedMs) === P.t('tlview.today');
            html('pkLastWhen', '<i class="pk-dot" aria-hidden="true"></i>' + facts([P.t('parking.now_parked'),
                s.clockUntrusted ? '' : ts('since', { time: (today ? '' : day(s.startedMs) + ', ') + P.fmtTime(s.startedMs) })]));
            html('pkLastTitle', '<span class="pk-location">' + esc(place(s)) + '</span>');
            html('pkLastSub', level ? '<b class="pk-level pk-location">' + esc(level) + '</b>' : '');
        } else {
            html('pkLastWhen', facts([endKnown(s) ? ts('away') : ts('last'), [dayOf(s), times(s)].filter(Boolean).join(', '),
                endKnown(s) ? duration(s) : ts('end_unknown')]));
            html('pkLastTitle', esc(saw.title));
            html('pkLastSub', where + (used || saw.why ? ' · ' + facts([used && ts(used.charged ? 'charged' : 'used', { value: used.value }), saw.why]) : ''));
        }
        const cell = (value, label) => '<div class="ts-cell"><b>' + esc(value) + '</b><span>' + esc(label) + '</span></div>';
        html('pkLastCells', !live ? '' : (duration(s) ? cell(duration(s), P.t('parking.stat_parked_for')) : '')
            + (used ? cell(used.value, used.charged ? P.t('parking.soc_charged') : ts('battery_used')) : ''));
        html('pkLastSaw', !live ? '' : '<div class="pk-saw is-' + saw.kind + '">' + SHIELD + '<span>' + facts([saw.title, saw.why]) + '</span></div>' + precision(s));
        const go = $('pkGo'), car = document.documentElement.getAttribute('data-android-embed') === '1';
        show('pkGo', live && hasFix(s) && !car);   // in the car there is nowhere to go
        if (hasFix(s)) go.href = 'https://www.google.com/maps/dir/?api=1&destination=' + s.gps.lat.toFixed(6) + ',' + s.gps.lng.toFixed(6) + '&travelmode=walking';
        strip(s, d);
    }

    /** A dot on a map looks exact: say so when it is not. */
    function precision(s) {
        if (!hasFix(s)) return '';
        const text = s.gps.quality === 'STALE' ? P.t('parking.gps_stale') : s.gps.accuracy >= 100 ? ts('approx', { meters: Math.round(s.gps.accuracy) }) : '';
        return text ? '<p class="pk-precision">' + esc(text) + '</p>' : '';
    }

    /** Clips and photos of the card's parking: read again only when the car says some of it changed. */
    function readDetail(s) {
        const shots = s.snapshots || {};
        const key = [s.sessionId, !!s.open, s.eventCount, shots.arrivedMs, shots.returnedMs].join();
        if (key !== detailKey) {
            detailKey = key;
            fetch('/api/parking/sessions/' + encodeURIComponent(s.sessionId), { cache: 'no-store' })
                .then((r) => { if (!r.ok) throw new Error('http ' + r.status); return r.json(); })
                .then((d) => {
                    if (key !== detailKey) return;
                    if (!d || !d.session) throw new Error('no session');
                    detail = state.last = d;
                    draw();
                })
                .catch(() => { if (key === detailKey) detailKey = null; });   // asked again at the next status
        }
        return detail && detail.session.sessionId === s.sessionId ? detail : null;
    }

    const LABELS = [['personCount', 'person'], ['vehicleCount', 'vehicle'], ['bikeCount', 'bike'], ['animalCount', 'animal']];

    /** The parking in pictures, in order: the photos and the two most serious clips. */
    function strip(s, d) {
        if (!d) {
            html('pkStrip', '');
            return;
        }
        const shots = s.snapshots || {}, items = [], assets = d.assets || {};
        const photo = (set, at, label) => {
            const src = set && (set.mosaic || set.front || set.right || set.rear || set.left);
            if (src) items.push({ at: at, html: '<div class="pk-shot"><button type="button" class="pk-shot-img" data-lightbox data-screenshot-private data-img="' + esc(src) + '" aria-label="' + esc(label) + '"></button>', label: esc(label) });
        };
        photo(assets.arrived, shots.arrivedMs || s.startedMs, ts('you_parked'));
        // Taken at any unlock or door: a return only when the parking ended there.
        const back = endKnown(s) && shots.returnedMs && s.endedMs - shots.returnedMs < 600000;
        photo(assets.returned, shots.returnedMs || s.endedMs, ts(back ? 'came_back' : 'opened'));
        const rank = (e) => (e.peakSeverity in SEVERITY ? SEVERITY[e.peakSeverity] : 3);
        const events = (d.events || []).filter((e) => e.filename).sort((a, b) => rank(a) - rank(b) || a.timestamp - b.timestamp);
        const picked = events.slice(0, 2).sort((a, b) => a.timestamp - b.timestamp);
        picked.forEach((e, i) => {
            const seen = LABELS.filter((l) => e[l[0]] > 0)[0];
            const cameras = e.cameras ? String(e.cameras).split(',').map((c) => P.t('parking.side_' + c)).join(', ') : '';
            const more = i === picked.length - 1 && events.length > 2 ? ts('more', { count: events.length - 2 }) : '';
            const thumb = e.heroThumbnailUrl || e.thumbnailUrl;
            items.push({ at: e.timestamp, more: more, label: facts([seen ? P.t('parking.' + seen[1]) : P.t('tlview.kindMotion'), cameras]),
                html: '<a class="pk-shot" href="events.html?file=' + encodeURIComponent(e.filename) + '" data-parking-clip="' + esc(e.filename) + '"><span class="pk-shot-img is-event" data-screenshot-private'
                    + (thumb ? ' data-img="' + esc(thumb) + '"' : '') + '>' + PLAY + '</span>' });
        });
        items.sort((a, b) => a.at - b.at);
        if (html('pkStrip', items.map((i) => i.html + '<b>' + esc(s.clockUntrusted ? '' : P.fmtTime(i.at)) + (i.more ? ' <small>' + esc(i.more) + '</small>' : '') + '</b><span>' + i.label + '</span>'
            + (i.html.indexOf('<a') === 0 ? '</a>' : '</div>')).join(''))) P.hydrateImages($('pkStrip'));
    }

    /** Only while parked, and Leaflet only then: classic and the list never load it. */
    function drawMap(s) {
        const at = s && s.open && hasFix(s) ? [s.gps.lat, s.gps.lng] : null, key = at ? at.join() : '', box = $('pkMap');
        show('pkMap', !!at);
        if (key === mapKey) {
            // Drawn while the page showed something else, it had no size.
            if (map && !map.getSize().x) { map.invalidateSize(false); map.setView(at, 17, { animate: false }); }
            return;
        }
        mapKey = key;
        if (map) { map.remove(); map = null; }
        if (!at) return;
        leaflet().then(() => {
            if (key !== mapKey) return;
            map = L.map(box, { zoomControl: false, attributionControl: false, dragging: false, touchZoom: false, scrollWheelZoom: false,
                doubleClickZoom: false, boxZoom: false, keyboard: false, tap: false }).setView(at, 17);
            BYD.theme.attachMapTiles(map);
            box.querySelectorAll('a').forEach((a) => { a.tabIndex = -1; });
            L.circleMarker(at, { radius: 11, color: '#fff', weight: 4, fillColor: '#5DDBB6', fillOpacity: 1, interactive: false }).addTo(map);
        }).catch(() => {
            if (key !== mapKey) return;
            mapKey = '';   // tried again at the next status
            show('pkMap', false);
        });
    }

    let loading = null;
    function leaflet() {
        if (window.L) return Promise.resolve();
        if (!loading) {
            loading = new Promise((resolve, reject) => {
                const css = document.createElement('link'), js = document.createElement('script');
                css.rel = 'stylesheet';
                css.href = '../shared/leaflet.css';
                js.src = '../shared/leaflet.js';
                js.onload = resolve;
                js.onerror = () => { loading = null; reject(new Error('leaflet')); };
                document.head.appendChild(css);
                document.head.appendChild(js);
            });
        }
        return loading;
    }

    /** The earlier parkings, one line each. */
    function rows(last) {
        if (state.loading && !state.sessions.length) {
            html('pkRows', '<div class="skeleton skeleton-card"></div>');
        } else {
            const days = [];
            state.sessions.filter((s) => !last || s.sessionId !== last.sessionId).forEach((s) => {
                const name = dayOf(s);
                if (!days.length || days[days.length - 1].name !== name) days.push({ name: name, rows: [] });
                days[days.length - 1].rows.push(row(s));
            });
            html('pkRows', days.map((d) => '<h3 class="day-header">' + esc(d.name) + '</h3><div class="card ts-day">' + d.rows.join('') + '</div>').join(''));
        }
        $('pkRows').onclick = (e) => {
            const el = e.target.closest('.ts-row');
            if (el) location.hash = '#/session/' + el.getAttribute('data-id');
        };
        show('pkOlder', state.sessions.length > 0 && P.moreSessions());
        $('pkOlder').disabled = state.loading;
    }

    function row(s) {
        const saw = sentry(s, s.eventCount || 0);
        return '<button type="button" class="ts-row" data-id="' + esc(s.sessionId) + '"><span class="ts-time">' + esc(times(s)) + '</span>'
            + '<b class="pk-where pk-location">' + facts([place(s), P.levelOf(s)]) + '</b>'
            + '<span class="pk-long">' + esc(duration(s)) + '</span>'
            + '<span class="pk-seen is-' + saw.kind + '">' + esc(saw.row) + '</span>' + CHEVRON + '</button>';
    }

    /** Nothing recorded yet, and the car said so. */
    function first(st, last) {
        const none = !!st && !last && !state.loading && !state.listFailed && !state.sessions.length;
        show('pkFirst', none);
        if (!none) return;
        $('pkFirstTitle').textContent = ts(st.enabled ? 'first_title' : 'intro_title');
        $('pkFirstText').textContent = ts(st.enabled ? 'first' : 'intro');
        show('pkFirstBtn', !st.enabled);
        $('pkFirstBtn').disabled = busy;
        $('pkFirstBtn').onclick = turnOn;
    }

    // ---------------------------------------------------------------- mode and settings

    /** Simple has no period: the whole history, page by page. Advanced and classic get their period back. */
    function follow() {
        const simple = mode() === 'simple';
        if (simple === isSimple) return;
        isSimple = simple;
        listKey = null;
        if (simple) classicDays = state.days;
        state.days = simple ? 0 : classicDays;
        if (state.listRequest) P.reload();
    }

    /** This page shows information, not options: the app-wide switch says what it brings here, and that it is app-wide. */
    function nameAdvancedTile() {
        const input = $('odAdvHere'), name = input && input.closest('label').querySelector('[data-i18n="ui_mode.show_advanced"]');
        if (!name) return;
        name.removeAttribute('data-i18n');
        name.innerHTML = '<span data-i18n="parking.simple.all">' + esc(ts('all')) + '</span>'
            + '<small class="ts-hint" data-i18n="parking.simple.all_hint">' + esc(ts('all_hint')) + '</small>';
        input.setAttribute('data-i18n-attr', 'aria-label:parking.simple.all');
        input.setAttribute('aria-label', ts('all'));
    }

    /** Turning the history off ends the parking under way: ask the car, not the page, whether there is one. */
    function setEnabled(input) {
        if (!mode() || input.checked) return ParkingSettings.save('enabled', input.checked);
        const back = () => ParkingSettings.paint(ParkingSettings.config, null);
        input.disabled = true;
        return fetch('/api/parking/status', { cache: 'no-store' }).then((r) => r.json()).then((st) => {
            if (!st || st.success !== true) throw new Error('unknown');
            if (!st.current) return true;
            return BYD.utils.confirmDialog({ title: ts('stop_title'), body: ts('stop_body'), confirmLabel: ts('stop_yes'),
                cancelLabel: P.t('common.cancel'), danger: true });
        }).then((yes) => (yes ? ParkingSettings.save('enabled', false) : back()), () => {
            back();
            BYD.utils.toast(P.t('parking.enable_failed'), 'error');
        }).then(() => { input.disabled = false; });
    }

    window.ParkingSimple = {
        mode: mode,
        draw: draw,
        setEnabled: setEnabled,
        /** Address lookup: in Simple one switch covers the online one too, and its line says so. */
        setAddresses: (input) => ParkingSettings.saveGeocoding('enabled', input.checked, isSimple && input.checked),
        /** The page revoked its pictures. */
        forget: () => { if ($('pkStrip')) $('pkStrip')._html = null; },
        /** `running` follows a save a moment later: not a fault meanwhile. */
        settling: (on) => { settling = on; draw(); },
        init: () => {
            follow();
            nameAdvancedTile();
            // The car app has its texts before the menu script has made the switch.
            document.addEventListener('app-shell:ready', nameAdvancedTile);
            window.addEventListener('od:ui-mode', () => {
                follow();
                if (state.listFailed) P.reload();   // each interface has its own way to say it
                P.renderHero((state.status && state.status.current) || null);
                draw();
            });
            window.addEventListener('byd:clock-changed', draw);
            if (BYD.i18n.onChange) BYD.i18n.onChange(draw);
        }
    };
})();
