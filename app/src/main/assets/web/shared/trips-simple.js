/**
 * New interface of the Trips page (#1944): the last trip, the totals of the period and one line per trip.
 * trips.js reads the data and calls _drawSimple() when some of it changed. Nothing here runs in classic.
 * Same syntax floor as trips.js; no flex gap.
 */
Object.assign(TRIPS, {
    // An average below this distance mostly shows the battery reading's step (about 0.6 kWh).
    SIMPLE_MIN_AVG_KM: 5,

    _simpleOn() {
        return document.documentElement.hasAttribute('data-od-ui');
    },

    /** Draw once after the current changes, however many callers asked. */
    _drawSimple() {
        if (this._simpleQueued || !this._simpleOn()) return;
        this._simpleQueued = true;
        Promise.resolve().then(() => {
            this._simpleQueued = false;
            this.renderSimple();
        });
    },

    _simpleInit() {
        this._nameAdvancedTile();
        // The car app has its texts before the menu script has made the switch.
        document.addEventListener('app-shell:ready', () => this._nameAdvancedTile());
        if (this._simpleOn()) this._simpleOrder();
        window.addEventListener('od:ui-mode', () => {
            this._simpleOrder();
            // The radar sizes itself from its box, hidden until now; the tabs show it in a listener of their own.
            requestAnimationFrame(() => {
                const radar = document.getElementById('radarChart');
                if (!radar || !this.radarScoresCache) return;
                radar.style.width = radar.style.height = '';
                this.renderRadar(radar, this.radarScoresCache);
            });
            // Drawn while hidden, in Simple: classic shows them at once.
            if (document.body.classList.contains('trip-detail-open')) this._simpleCharts();
            this._redrawTrip();
            if (!this._simpleOn()) return;
            // Simple only offers 7 and 30 days: a window picked in Advanced would show without its name.
            if (document.documentElement.getAttribute('data-od-ui') === 'simple' && this._hydrated
                    && (this.rangeFromMs != null || (this.currentDays !== 7 && this.currentDays !== 30))) this.filterByDays(7);
            this._drawSimple();
        });
        if (BYD.i18n.onChange) BYD.i18n.onChange(() => { this._redrawTrip(); this._drawSimple(); });
        this._drawSimple();
    },

    /** This page shows information, not options: the app-wide switch says what it brings here, and that it is app-wide. */
    _nameAdvancedTile() {
        const input = document.getElementById('odAdvHere');
        const name = input && input.closest('label').querySelector('[data-i18n="ui_mode.show_advanced"]');
        if (!name) return;
        name.removeAttribute('data-i18n');
        name.innerHTML = '<span data-i18n="trip.simple.charts">' + this.esc(BYD.i18n.t('trip.simple.charts')) + '</span>'
            + '<small class="ts-hint" data-i18n="trip.simple.charts_hint">' + this.esc(BYD.i18n.t('trip.simple.charts_hint')) + '</small>';
        input.setAttribute('data-i18n-attr', 'aria-label:trip.simple.charts');
        input.setAttribute('aria-label', BYD.i18n.t('trip.simple.charts'));
    },

    renderSimple() {
        if (!this._simpleOn() || !document.getElementById('tsLast')) return;
        // Not read from the car: its switches and rate would show made-up values.
        document.querySelector('.ts-settings').classList.toggle('ts-off', !this._configLoaded);
        document.getElementById('tripsEnabled').setAttribute('aria-label', this._ts('record'));
        document.getElementById('tsPeriod').classList.toggle('ts-off', !!this._listFailed && !this.trips.length);
        this._simpleNote();
        this._simpleLast();
        this._simpleTotals();
        this._simpleList();
        this._simpleDriving();
        // A link to the settings scrolled before they were read and shown.
        if (this._hydrated && !this._simpleLinked) {
            this._simpleLinked = true;
            if (location.hash === '#storage') document.querySelector('.ts-settings').scrollIntoView();
        }
    },

    /** Only what changed: a redraw would drop the keyboard focus and a tap under way. */
    _simpleHtml(id, html) {
        const el = document.getElementById(id);
        if (el._simpleHtml !== html) el.innerHTML = el._simpleHtml = html;
    },

    // ==================== FIGURES ====================

    _ts(key, vars) {
        return BYD.i18n.t('trip.simple.' + key, vars);
    },

    /** Did a hybrid's engine run? null when unknown; a daemon without the field only knows electric cars. */
    _simpleEngine(t) {
        return typeof t.engineRan === 'boolean' ? t.engineRan : t.isPhev ? null : false;
    },

    /**
     * What a trip used, as [value, unit, label key], or null when it was not recorded. An average only when it is true:
     * a hybrid's engine did not drive part of the way, and the trip is long enough for the battery's reading.
     */
    simpleEnergy(t) {
        const kwh = this.signedEnergy(t), km = t.distanceKm || 0, engine = this._simpleEngine(t);
        const known = (t.kwhStart > 0 && t.kwhEnd > 0) || t.energyMetered;
        if (!known || (kwh === 0 && !t.energyMetered)) return null;
        // The engine may have charged it: only an electric car surely recovered it by braking.
        if (kwh < 0) return [BYD.units.num(-kwh, 1), 'kWh', engine === false ? 'recovered' : 'gained'];
        const per100 = km > 0 ? kwh / km * 100 : 0;
        if (engine === false && km >= this.SIMPLE_MIN_AVG_KM && per100 > 0 && per100 <= 100) {
            return [BYD.units.num(BYD.units.per100Val(per100), 1), BYD.units.consumptionLabel(), 'consumption'];
        }
        return [BYD.units.num(kwh, 1), 'kWh', 'electricity'];
    },

    _simpleVolume(litres) {
        return this.fuelUnit === 'gal' ? [BYD.units.num(litres / this.LITRES_PER_GAL, 1), 'gal'] : [BYD.units.num(litres, 1), 'L'];
    },

    /** Petrol per 100 km when it was metered or the gauge moved enough, else the volume; null when none is known. */
    simplePetrol(t) {
        const litres = t.litresUsed || 0, km = t.distanceKm || 0;
        if (!(litres > 0.05)) return null;
        const measured = (t.fuelConStart >= 0 && t.fuelConEnd >= t.fuelConStart) || t.fuelPctStart - t.fuelPctEnd >= 4;
        if (measured && km >= this.SIMPLE_MIN_AVG_KM && BYD.units.mode !== 'mi' && this.fuelUnit !== 'gal') {
            return [BYD.units.num(litres / km * 100, 1), 'L/100km'];
        }
        return this._simpleVolume(litres);
    },

    /** The cost as [text, label key]; the label says when one of a hybrid's two parts is or may be missing. Null when unknown. */
    simpleCost(t) {
        const engine = this._simpleEngine(t);
        if (t.tripCost > 0) {
            const key = t.fuelCost > 0 ? (!(t.electricCost > 0) && t.energyUsedKwh > 0 ? 'cost_no_electricity' : 'cost')
                : engine === true ? 'cost_no_petrol' : engine === null ? 'cost_partial' : 'cost';
            return [BYD.units.money(t.tripCost, t.currency || this.currency || '$', 2), key];
        }
        // Recorded before a rate was set: today's rate, as in the classic list.
        if (engine === false && t.energyUsedKwh > 0 && this.electricityRate > 0) {
            return [BYD.units.money(t.energyUsedKwh * this.electricityRate, this.currency || '$', 2), 'cost'];
        }
        return null;
    },

    simpleBattery(from, to) {
        return Math.round(from) + '%<span class="rtl-flip-arrow"> → </span>' + Math.round(to) + '%';
    },

    _simpleDist(km) {
        return BYD.units.dist(km, BYD.units.distVal(km) < 10 ? 1 : 0);
    },

    /** A figure in a line of several: in Arabic and Hebrew its number must not join the unit before it. */
    _simplePart(value, unit) {
        return '<bdi>' + this.esc(value) + (unit ? ' <small>' + this.esc(unit) + '</small>' : '') + '</bdi>';
    },

    /** One figure: value (markup allowed), its unit, its name (escaped here). */
    simpleCell(value, unit, label) {
        return '<div class="ts-cell"><b>' + value + (unit ? ' <small>' + this.esc(unit) + '</small>' : '') + '</b><span>' + this.esc(label) + '</span></div>';
    },

    /** The figures of one trip besides its distance and duration, those that are known. */
    simpleTripCells(t) {
        const energy = this.simpleEnergy(t), petrol = this.simplePetrol(t), cost = this.simpleCost(t), cells = [];
        if (energy) cells.push(this.simpleCell(this.esc(energy[0]), energy[1], this._ts(energy[2])));
        if (petrol) cells.push(this.simpleCell(this.esc(petrol[0]), petrol[1], this._ts('petrol')));
        if (cost) cells.push(this.simpleCell(this.esc(cost[0]), '', this._ts(cost[1])));
        if (this.hasSocPair(t)) cells.push(this.simpleCell(this.simpleBattery(t.socStart, t.socEnd), '', this._ts('battery')));
        if (this.hasScoreData(t)) cells.push(this.simpleCell(this.getAvgScore(t), '/100', this._ts('score')));
        return cells;
    },

    // ==================== BLOCKS ====================

    /** What stops the page, with the button that fixes it. */
    _simpleNote() {
        const note = document.getElementById('tsNote'), btn = document.getElementById('tsNoteBtn');
        // Off since the car started, no trip can be read either: turning it on is what helps.
        const off = this._configLoaded && this.tripsEnabled === false;
        const failed = !off && this._listFailed && !this.trips.length;
        const toggle = document.getElementById('tripsEnabled');
        // A change on its way: keep the line until the car has answered.
        if (toggle && toggle.disabled) { btn.disabled = true; return; }
        btn.disabled = !!this._listPending && failed;
        note.classList.toggle('is-shown', !!(failed || off));
        if (!failed && !off) return;
        this.setEl('tsNoteText', this._ts(failed ? 'load_failed' : 'off'));
        btn.textContent = failed ? BYD.i18n.t('common.retry') : BYD.i18n.t('trip.enable_now');
        btn.onclick = () => { if (failed) this._refreshAfterReconnect(); else this.enableFromEmptyState(); };
    },

    /** The newest trip of a day window. A picked range has no "last trip", while driving the live card leads, and just after a trip its row is not written yet. */
    _simpleLastTrip() {
        return this.rangeFromMs == null && !this._liveTripShown && !this._tripJustEnded ? this.trips[0] || null : null;
    },

    _simpleLast() {
        const card = document.getElementById('tsLast'), t = this._simpleLastTrip();
        // Another period is loading: the last trip stays the last trip.
        if (!t && this._listPending && this.rangeFromMs == null && !this._liveTripShown) return;
        card.classList.toggle('is-shown', !!t);
        if (!t) return;
        const start = new Date(t.startTime), lang = BYD.i18n.getLang();
        this.setEl('tsLastWhen', this._ts('last_trip', { when: start.toLocaleDateString(lang, { weekday: 'long', month: 'short', day: 'numeric' }) + ', ' + BYD.clock.time(start, lang) }));
        this._simpleHtml('tsLastTitle', this._simplePart(this._simpleDist(t.distanceKm || 0)) + ' · ' + this._simplePart(this.formatDuration(t.durationSeconds)));
        this._simpleHtml('tsLastCells', this.simpleTripCells(t).join(''));
        card.onclick = () => this.showDetail(t.id);
        this._simpleMap(t);
    },

    /** The route of the last trip: read once per trip, not on every draw. */
    async _simpleMap(t) {
        const box = document.getElementById('tsMap');
        if (this._simpleMapId === t.id) {
            // Drawn or fitted while its card was hidden, it has no size yet.
            if (this._simpleLeaflet && !this._simpleLeaflet.getSize().x) this._simpleFit();
            return;
        }
        this._simpleMapId = t.id;
        if (this._simpleLeaflet) { this._simpleLeaflet.remove(); this._simpleLeaflet = null; }
        box.classList.remove('is-shown');
        if (typeof L === 'undefined') return;
        let gps = null;
        try {
            const data = await (await fetch('/api/trips/' + t.id + '/gps?points=400')).json();
            gps = data && data.gps || [];   // refused: this trip has no route file, the figures stand alone
        } catch (e) { /* not answered: asked again on the next draw */ }
        if (this._simpleMapId !== t.id) return;
        if (!gps) { this._simpleMapId = null; return; }
        if (gps.length < 2) return;
        box.classList.add('is-shown');
        const map = this._simpleLeaflet = L.map(box, { zoomControl: false, attributionControl: false, dragging: false, touchZoom: false,
            scrollWheelZoom: false, doubleClickZoom: false, boxZoom: false, keyboard: false, tap: false });
        this._simpleBounds = L.latLngBounds(gps);
        this._simpleFit();
        BYD.theme.attachMapTiles(map);
        box.querySelectorAll('a').forEach((a) => { a.tabIndex = -1; });   // the card is the only target here
        L.polyline(gps, { color: '#5DDBB6', weight: 5, interactive: false }).addTo(map);
        [[gps[0], '#22C55E'], [gps[gps.length - 1], '#EF4444']].forEach((m) => L.circleMarker(m[0],
            { radius: 8, color: '#fff', weight: 3, fillColor: m[1], fillOpacity: 1, interactive: false }).addTo(map));
    },

    /** Also after the list was hidden behind a trip: a map drawn then had no size. */
    _simpleFit() {
        if (!this._simpleLeaflet) return;
        this._simpleLeaflet.invalidateSize(false);
        this._simpleLeaflet.fitBounds(this._simpleBounds, { padding: [28, 28], maxZoom: 16, animate: false });
    },

    simplePeriod(days) {
        if (days === this.currentDays && this.rangeFromMs == null && !this._listFailed && this._periodTotals) return;
        this.filterByDays(days);
    },

    _simpleTotals() {
        [7, 30].forEach((d) => {
            const btn = document.getElementById('tsDays' + d), on = this.rangeFromMs == null && this.currentDays === d;
            btn.classList.toggle('active', on);
            btn.setAttribute('aria-pressed', on ? 'true' : 'false');
        });
        const p = this._periodTotals, u = BYD.units, cells = [];
        if (p && p.tripCount > 0) {
            const kwh = Number(p.totalEnergyKwh) || 0, litres = Number(p.totalLitres) || 0, km = Number(p.totalDistanceKm) || 0;
            cells.push(this.simpleCell(this.esc(this._simpleDist(km)), '', this._simpleCount(p.tripCount)));
            // Without these fields (older daemon) the average would count trips whose energy is unknown.
            if (p.consumptionKm >= this.SIMPLE_MIN_AVG_KM && p.consumptionKwh > 0) {
                cells.push(this.simpleCell(this.esc(u.num(u.per100Val(p.consumptionKwh / p.consumptionKm * 100), 1)), u.consumptionLabel(),
                    this._ts(p.anyPhev ? 'average_electric' : 'average')));
            }
            if (kwh > 0) cells.push(this.simpleCell(this.esc(u.num(kwh, 1)), 'kWh', this._ts('electricity')));
            if (litres > 0.05) {
                const rate = p.fuelKm >= this.SIMPLE_MIN_AVG_KM && u.mode !== 'mi' && this.fuelUnit !== 'gal';
                const v = rate ? [u.num(litres / p.fuelKm * 100, 1), 'L/100km'] : this._simpleVolume(litres);
                cells.push(this.simpleCell(this.esc(v[0]), v[1], this._ts('petrol')));
            }
            cells.push(this._simpleTotalCost(p, kwh));
        }
        this._simpleHtml('tsTotals', cells.join(''));
    },

    _simpleTotalCost(p, kwh) {
        const cost = Number(p.totalCost) || 0;
        // Amounts in two currencies have no sum.
        if (p.mixedCurrencies) return this.simpleCell('--', '', this._ts('cost_mixed'));
        if (cost > 0) {
            const fuel = Number(p.totalFuelCost) || 0, partial = p.partlyPricedTrips > 0, some = p.pricedTrips != null && p.pricedTrips < p.tripCount;
            const missing = !fuel && (partial || p.totalLitres > 0.05) ? 'cost_no_petrol'
                : kwh > 0 && cost - fuel < 0.005 ? 'cost_no_electricity' : partial ? 'cost_partial' : '';
            return this.simpleCell(this.esc(BYD.units.money(cost, p.costCurrency || this.currency || '$', 2)), '',
                missing ? this._ts(some ? 'cost_partial' : missing) : some ? this._ts('cost_some', { priced: p.pricedTrips, total: p.tripCount }) : this._ts('cost'));
        }
        if (this.electricityRate > 0) {
            return kwh > 0 && !p.anyPhev ? this.simpleCell(this.esc(BYD.units.money(kwh * this.electricityRate, this.currency || '$', 2)), '', this._ts('cost')) : '';
        }
        return this._configLoaded ? '<div class="ts-cell"><button type="button" class="btn btn-secondary" onclick="TRIPS.simpleRate()">' + this.esc(this._ts('add_rate')) + '</button></div>' : '';
    },

    simpleRate() {
        const input = document.getElementById('rateInput'), folded = input.closest('.card.is-collapsed');
        const show = () => input.scrollIntoView({ block: 'center' });
        const go = () => {
            show();
            // The keyboard makes the page shorter once it is open.
            window.addEventListener('resize', show);
            setTimeout(() => window.removeEventListener('resize', show), 1500);
            input.focus();
        };
        if (!folded) { go(); return; }
        folded.querySelector('.card-header').click();
        setTimeout(go, 340);   // hidden, so not focusable, until it has unfolded
    },

    /** plural() has no English fallback for a language the sheets have not reached yet; t() has. */
    _simpleCount(n) {
        const text = BYD.i18n.plural('trip.simple.count', n);
        return text === 'trip.simple.count' ? this._ts('count', { count: n }) : text;
    },

    _simpleList() {
        const box = document.getElementById('tsList');
        const last = this._simpleLastTrip(), rows = this.trips.filter((t) => t !== last);
        if (!this.trips.length) {
            // Loading keeps the placeholders; a failure already has its line on top.
            this._simpleHtml('tsList', this._listPending || !this._hydrated ? '<div class="skeleton skeleton-card"></div><div class="skeleton skeleton-card"></div>'
                : this._listFailed ? '' : '<p class="ts-empty">' + this.esc(this._ts('none')) + '</p>');
            return;
        }
        const groups = this._groupTripsByDay(rows), lang = BYD.i18n.getLang();
        const plus = { cost_no_petrol: this._ts('plus_petrol'), cost_no_electricity: this._ts('plus_electricity') };
        const small = (v) => v ? this._simplePart(v[0], v[1]) : '';
        this._simpleHtml('tsList', Object.keys(groups).map((day) => '<h3 class="day-header">' + this.esc(day) + '</h3><div class="card ts-day">'
            + groups[day].map((t) => {
                const cost = this.simpleCost(t), used = [small(this._simpleRowEnergy(t)), small(this.simplePetrol(t))].filter(Boolean).join(' · ');
                return '<button type="button" class="ts-row" data-trip="' + this.esc(t.id) + '"><span class="ts-time">' + this.esc(BYD.clock.time(new Date(t.startTime), lang)) + '</span>'
                    + '<b class="ts-dist">' + this.esc(this._simpleDist(t.distanceKm || 0)) + '</b><span class="ts-dur">' + this.esc(this.formatDuration(t.durationSeconds)) + '</span>'
                    + '<span class="ts-used">' + used + '</span><b class="ts-cost">' + (cost ? this.esc(cost[0]) + (plus[cost[1]] ? ' <small>' + this.esc(plus[cost[1]]) + '</small>' : '') : '') + '</b>'
                    + '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 18 6-6-6-6"/></svg></button>';
            }).join('') + '</div>').join(''));
        box.onclick = (e) => {
            const row = e.target.closest('.ts-row');
            if (row) this.showDetail(row.getAttribute('data-trip'));
        };
    },

    /** A line has no labels: energy that came back reads as "+0.6 kWh". */
    _simpleRowEnergy(t) {
        const e = this.simpleEnergy(t);
        return e && (e[2] === 'recovered' || e[2] === 'gained') ? ['+' + e[0], e[1]] : e;
    },

    _simpleDriving() {
        const dna = this.radarScoresCache, range = this._lastRangePayload && this._lastRangePayload.range;
        const score = dna && dna.overall > 0 ? BYD.units.num(dna.overall) + ' /100' : '';
        // A hybrid's range is with its petrol: the car sends that sum when it knows both. During a drive it is out of date.
        const km = range && range.predictedRangeKm > 0 && !this._liveTripShown && !this._tripJustEnded ? BYD.units.dist(this._lastRangePayload.totalRangeKm || range.predictedRangeKm) : '';
        this.setEl('tsScore', score);
        this.setEl('tsRange', km);
        // Without a learned petrol range, that sum is mostly the car's own figure.
        document.getElementById('tsRangeHint').classList.toggle('ts-off', !!(km && this._lastRangePayload.totalRangeKm && !this._lastRangePayload.fuelRange));
        document.getElementById('tsScoreRow').classList.toggle('ts-off', !score);
        document.getElementById('tsRangeRow').classList.toggle('ts-off', !km);
        document.getElementById('tsDriving').classList.toggle('ts-off', !score && !km);
    },

    // ==================== ONE TRIP ====================

    _simpleStat(value, unit, label) {
        return '<div class="detail-stat"><div class="detail-stat-value">' + value + (unit ? ' <small>' + this.esc(unit) + '</small>' : '')
            + '</div><div class="detail-stat-label">' + this.esc(label) + '</div></div>';
    },

    /** The interface or the language changed: the figures again, and the route card, which says "usual" by its interface's rule. */
    _redrawTrip() {
        if (!this._simpleTrip) return;
        this.simpleDetail(this._simpleTrip);
        this.loadRouteComparison(this._simpleTrip, this._activeDetailRequest);
    },

    /** Simple's figures of the open trip; null empties them, `failed` when it could not be read. */
    simpleDetail(t, failed) {
        // Kept: the interface can change while the trip is open.
        this._simpleTrip = t;
        const stats = document.getElementById('tsStats'), line = document.getElementById('tsUsual');
        if (!stats) return;
        line.classList.remove('is-better');
        line.textContent = failed ? this._ts('trip_failed') : '';
        stats.innerHTML = document.getElementById('tsFacts').innerHTML = '';
        document.getElementById('tsMore').classList.toggle('ts-off', !t);
        if (!t || !this._simpleOn()) return;
        const u = BYD.units, i = BYD.i18n, energy = this.simpleEnergy(t), petrol = this.simplePetrol(t), cost = this.simpleCost(t), cells = [];
        const add = (value, unit, label) => cells.push(this._simpleStat(value, unit, label));
        add(this.esc(this._simpleDist(t.distanceKm || 0)), '', i.t('trip.live.distance'));
        add(this.esc(this.formatDuration(t.durationSeconds || 0)), '', i.t('trip.detail.duration'));
        if (energy) add(this.esc(energy[0]), energy[1], this._ts(energy[2]));
        if (petrol) add(this.esc(petrol[0]), petrol[1], this._ts('petrol'));
        if (cost) add(this.esc(cost[0]), '', this._ts(cost[1]));
        if (this.hasSocPair(t)) add(this.simpleBattery(t.socStart, t.socEnd), '', this._ts('battery'));
        if (energy && energy[2] === 'consumption') add(this.esc(u.num(t.energyUsedKwh, 1)), 'kWh', this._ts('electricity'));
        if (t.avgSpeedKmh > 0) add(this.esc(u.num(u.speedVal(t.avgSpeedKmh), 0)), u.speedLabel(), this._ts('avg_speed'));
        if (this.hasScoreData(t)) add(this.getAvgScore(t), '/100', this._ts('score'));
        stats.innerHTML = cells.join('');
        if (!energy && !cost) line.textContent = this._ts('not_recorded');
        this._simpleFacts(t);
    },

    _simpleFacts(t) {
        const u = BYD.units, cells = [], energy = this.simpleEnergy(t);
        const add = (value, unit, key) => cells.push(this.simpleCell(value, unit, this._ts(key)));
        const arrow = '<span class="rtl-flip-arrow"> → </span>';
        if (t.maxSpeedKmh > 0) add(this.esc(u.num(u.speedVal(t.maxSpeedKmh), 0)), u.speedLabel(), 'max_speed');
        if (t.extTempC) add(this.esc(u.num(t.extTempC, 0)), '°C', 'outside');   // 0 is also "not read"
        if (t.elevationGainM > 0) add(this.esc(u.num(t.elevationGainM, 0)), 'm', 'climb');
        if (t.elevationLossM > 0) add(this.esc(u.num(t.elevationLossM, 0)), 'm', 'descent');
        if (t.odometerStartKm > 0 && t.odometerEndKm > 0) {
            // Not distVal(): it rounds, and a decimal after that is made up.
            const conv = (km) => u.mode === 'mi' ? km * u.KM_TO_MI : km, d = conv(t.odometerEndKm - t.odometerStartKm) < 10 ? 1 : 0;
            add(this.esc(u.num(conv(t.odometerStartKm), d)) + arrow + this.esc(u.num(conv(t.odometerEndKm), d)), u.distLabel(), 'odometer');
        }
        if (energy && energy[2] === 'consumption') add(this.esc(u.num(u.effVal(t.distanceKm / t.energyUsedKwh), 1)), u.efficiencyLabel(), 'per_kwh');
        if (t.fuelPctStart >= 0 && t.fuelPctEnd >= 0) add(this.simpleBattery(t.fuelPctStart, t.fuelPctEnd), '', 'tank');
        if (t.electricityRate > 0) add(this.esc(u.money(t.electricityRate, t.currency || this.currency || '$', 2)), '/kWh', 'rate');
        const watch = document.getElementById('tripWatchDriveLink');
        if (watch && watch.style.display !== 'none') {
            cells.push('<div class="ts-cell"><a class="btn btn-secondary" href="' + this.esc(watch.getAttribute('href')) + '">' + this.esc(watch.textContent) + '</a></div>');
        }
        document.getElementById('tsFacts').innerHTML = cells.join('');
    },

    /** The one rule for "usual", for the route card too: two other trips about as long, none with the engine; null without them. */
    _againstUsual(t, similar) {
        if (!this._simpleOn()) return undefined;
        const known = (x) => this._simpleEngine(x) === false && x.energyUsedKwh > 0 && x.distanceKm >= this.SIMPLE_MIN_AVG_KM;
        if (!known(t)) return null;
        // Same start and end is not the same trip: a round trip from home can be any length.
        const others = similar.filter((x) => known(x) && Math.abs(x.distanceKm / t.distanceKm - 1) <= 0.2);
        if (others.length < 2) return null;
        const kwh = others.reduce((sum, x) => sum + x.energyUsedKwh, 0) / others.length;
        const pct = Math.round((t.energyUsedKwh / kwh - 1) * 100);
        return { kwh, pct, text: BYD.i18n.t('trip.route_compare.' + (pct === 0 ? 'same_energy' : pct < 0 ? 'less_energy' : 'more_energy'), { pct: Math.abs(pct) }) };
    },

    _simpleUsual(t, similar) {
        const line = document.getElementById('tsUsual'), usual = this._againstUsual(t, similar);
        if (!line || !usual) return;
        line.classList.toggle('is-better', usual.pct < 0);
        line.textContent = usual.text;
    },

    /** Simple opens the rest under the map. Moved in the page, not with CSS, so that Tab follows what is seen. */
    _simpleOrder() {
        const simple = document.documentElement.getAttribute('data-od-ui') === 'simple';
        document.getElementById(simple ? 'tsMore' : 'detailSummary')
            .after(document.getElementById('detailRecoveredBanner'), document.getElementById('timelineSliderCard'));
    },

    /** Open or close the rest of the trip. The charts drawn while hidden had no size: draw them again. */
    simpleMore(open) {
        const box = document.getElementById('tripDetail');
        const on = open === undefined ? !box.classList.contains('ts-more-open') : open;
        box.classList.toggle('ts-more-open', on);
        document.getElementById('tsMoreBtn').setAttribute('aria-expanded', on ? 'true' : 'false');
        if (on) this._simpleCharts();
    },

    _simpleCharts() {
        if (document.getElementById('routeSparkline')) this.drawRouteSparkline(this._routeEnergyPoints || []);
        if (!this.telemetryCache) return;
        [['timelineChart', 'renderTimeline'], ['speedHistogram', 'renderSpeedHistogram']].forEach((c) => {
            const canvas = document.getElementById(c[0]);
            // Reduced motion gives everything a 0.01 ms transition: the width would be read before it changed.
            canvas.style.setProperty('transition', 'none', 'important');
            canvas.style.width = canvas.style.height = '';
            try { this[c[1]](canvas, this.telemetryCache); } catch (e) { console.error('[Trips] ' + c[1] + ' failed:', e.message || e); }
        });
    }
});
