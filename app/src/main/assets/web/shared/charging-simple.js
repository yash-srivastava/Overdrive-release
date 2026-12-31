/**
 * New interface of the Charging page (#1944): the charge under way, the battery in one line, then the month with
 * its cost and its charges; one charge, its cost first and its power. charging.js reads the data and calls _drawSimple() when some of it changed.
 * Nothing here runs in classic. Same syntax floor as charging.js; no flex gap.
 */
Object.assign(CHARGING, {
    SIMPLE_LIMIT: 200,   // the server's page cap
    // The classic words the new interface says otherwise (_t).
    SIMPLE_WORDS: {
        'charge.tariff_saved': 'price_saved', 'charge.tariff_deleted': 'price_deleted',
        'charge.tariff_err_save': 'err_save', 'charge.tariff_err_delete': 'err_delete', 'charge.tariff_limit': 'err_limit',
        'charge.tariff_err_no_rate': 'err_no_price', 'charge.tariff_err_rate_range': 'err_range', 'charge.tariff_err_radius': 'err_radius',
        'charge.tariff_err_label': 'err_name', 'charge.tariff_err_dupe_label': 'err_dupe',
        'charge.tariff_auto_hint': 'saved_place', 'charge.tariff_reprice_pending': 'reprice_later',
        'charge.tariff_reprice_failed': 'reprice_failed', 'charge.tariff_reprice_unconfirmed': 'reprice_unconfirmed',
        'charge.tariff_confirm_delete': 'delete_price_body', 'charge.tariff_unnamed': 'unnamed_place',
        'charge.tariff_no_rate': 'no_price_set', 'charge.tariff_no_gps': 'no_position',
        'charge.tariff_ac_short': 'per_kwh', 'charge.tariff_dc_short': 'fast_charger', 'charge.tariff_pill_here': 'here',
        'charge.tariff_fallback_global': 'elsewhere_price', 'charge.tariff_fallback_default': 'elsewhere_place',
        'charge.deleted': 'charge_deleted', 'charge.delete_failed': 'err_delete_charge'
    },
    SIMPLE_CHEVRON: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 18 6-6-6-6"/></svg>',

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

    _cs(key, vars) {
        return BYD.i18n.t('charge.simple.' + key, vars);
    },

    _simpleKey(key) {
        const word = this.SIMPLE_WORDS[key];
        return word && this._simpleOn() ? 'charge.simple.' + word : key;
    },

    _simpleInit() {
        this._month = this._thisMonth();
        this._simpleMode();
        this._nameAdvancedTile();
        // The car app has its texts before the menu script has made the switch.
        document.addEventListener('app-shell:ready', () => this._nameAdvancedTile());
        window.addEventListener('od:ui-mode', () => {
            const read = this._periodKey() + this.pageSize;
            this._simpleMode();
            this._syncTabPresentation();
            if (read !== this._periodKey() + this.pageSize) {
                if (!this._monthOn) this._showSkeleton();   // its list is empty until the answer
                // Everything, not the list alone: that would drop a first load still under way, settings included.
                this._restartVisibleRefresh(true);
            }
            // Worded per interface, and going back to classic does not read them again.
            if (this.tariffs.length) this.renderTariffs();
            else this._renderTariffFallbackNote();
            this._redrawHeader();
            // Charts drawn while hidden had no size.
            setTimeout(() => this._repaintAll(), 0);
            this._drawSimple();
        });
        if (BYD.i18n.onChange) BYD.i18n.onChange(() => {
            if (this._simpleOn()) this._redrawHeader();
            this._drawSimple();
        });
        this._drawSimple();
    },

    /** The open charge's title and warning are worded per interface and language. */
    _redrawHeader() {
        if (this._currentDetailSession) this._fillDetailHeader(this._currentDetailSession, this.currentSessionId);
    },

    /** This page shows information, not options: the app-wide switch says what it brings here, and that it is app-wide. */
    _nameAdvancedTile() {
        const input = document.getElementById('odAdvHere');
        const name = input && input.closest('label').querySelector('[data-i18n="ui_mode.show_advanced"]');
        if (!name) return;
        name.removeAttribute('data-i18n');
        name.innerHTML = '<span data-i18n="charge.simple.charts">' + this._esc(this._cs('charts')) + '</span>'
            + '<small class="ts-hint" data-i18n="charge.simple.charts_hint">' + this._esc(this._cs('charts_hint')) + '</small>';
        input.setAttribute('data-i18n-attr', 'aria-label:charge.simple.charts');
        input.setAttribute('aria-label', this._cs('charts'));
    },

    // ==================== THE MONTH ====================

    _thisMonth() {
        const now = new Date();
        return new Date(now.getFullYear(), now.getMonth(), 1).getTime();
    },

    /** The classic custom range does the reading: server, stale replies, refresh and export follow it. */
    _simpleRange() {
        const from = new Date(this._month);
        this._rangeFrom = this._month;
        this._rangeTo = new Date(from.getFullYear(), from.getMonth() + 1, 1).getTime() - 1;
        this.currentOffset = 0;
        this._older = true;
        this._olderFor = null;   // a late answer is about the month left
        this._listFailed = false;
    },

    /** Simple reads one calendar month; Advanced and classic keep the classic period. */
    _simpleMode() {
        const month = document.documentElement.getAttribute('data-od-ui') === 'simple';
        this.pageSize = month ? this.SIMPLE_LIMIT : 20;   // a month has no "Load more"; Advanced has
        if (month === !!this._monthOn) return;
        this._monthOn = month;
        if (!month) {
            [this._rangeFrom, this._rangeTo] = this._classicRange;
            return;
        }
        this._classicRange = [this._rangeFrom, this._rangeTo];
        this._simpleRange();
        // Hidden here, a sort or a place filter would still drive the export and Previous / Next.
        this.sortOrder = 'recent';
        this._setInput('sessionSort', 'recent');
        if (this.locationTariffFilter) this.setLocationFilter('');
    },

    simpleMonth(step) {
        const d = new Date(this._month), month = new Date(d.getFullYear(), d.getMonth() + step, 1).getTime();
        if (month > this._thisMonth()) return;
        this._month = month;
        this._simpleRange();
        this._loadCurrentLivePair();
        this._drawSimple();
    },

    // ==================== READS ====================

    /** After a good summary and list; `retry` reads again what a first load never got. */
    _simpleRead(reply, retry) {
        this._liveCopy = !!reply.savedCopy;
        if (!this._simpleOn() || reply.savedCopy) return;
        if (retry && !this._configCar) this.loadConfig();
        if (retry && !this._tariffsCar) this.loadTariffs();
        this._findOpen();
        this._findOlder();
        this._readShownAgain();
    },

    /**
     * The shown charge, read again until the car itself gave it (not a phone's saved copy), then while it is under way
     * from another month: the list keeps the others current.
     */
    _readShownAgain() {
        const id = this.currentSessionId, shown = this._currentDetailSession, generation = this._detailGeneration;
        if (!this._monthOn || id == null || !shown
            || (this._detailCar === id && (!shown.inProgress || this._sessionPagerIndex(this.sessions) >= 0))) return;
        this._fetchJson('/api/charging/' + id).then((d) => {
            const session = this._payload(d, 'session', false, true);
            if (!session || d.savedCopy || !this._isCurrentDetail(id, generation)) return;
            this._detailCar = id;
            this._detailFailed = false;
            this._fillDetailHeader(session, id);
        }).catch(() => {});
    },

    _isCharging(row) {
        return row.inProgress === true && row.chargingNow !== false;
    },

    _openRow() {
        return this.sessions.filter(this._isCharging)[0] || this._openSeen || null;
    },

    /** The charge under way started in another month than the one shown: read it on its own. */
    _findOpen() {
        const live = this.summaryCache && this.summaryCache.live;
        const request = this._openRequest = (this._openRequest || 0) + 1;
        const off = this._configCar && this._configBaseline.enabled === false;   // nothing is recorded, nothing to find
        if (!live || !live.charging || off || this.sessions.some(this._isCharging)) {
            this._openSeen = null;
            return;
        }
        this._fetchJson('/api/charging?days=0&limit=5').then((d) => {
            if (request !== this._openRequest || d.savedCopy) return;
            this._openSeen = (this._payload(d, 'sessions', true, true) || []).filter(this._isCharging)[0] || null;
            this._drawSimple();
        }).catch(() => {});
    },

    /** Is there a charge before the month shown? Asked once per month; unknown leaves the arrow usable. */
    _findOlder() {
        const from = this._rangeFrom;
        if (!this._monthOn || this._olderFor === from) return;
        this._olderFor = from;
        this._fetchJson('/api/charging?from=0&to=' + (from - 1) + '&limit=1').then((d) => {
            const rows = this._payload(d, 'sessions', true, true);
            if (this._olderFor !== from || !rows || d.savedCopy) return;
            this._older = rows.length > 0;
            this._drawSimple();
        }).catch(() => { if (this._olderFor === from) this._olderFor = null; });
    },

    // ==================== FIGURES ====================

    /** What may be said of one charge: no energy from contradictory data, and how exact the rest is. */
    _fig(r) {
        return {
            kwh: r.powerDataQuality !== 'poisoned' && r.energyAdded > 0 ? r.energyAdded : 0,
            // To the cent, so that lines and totals add up.
            cost: r.cost == null ? null : Math.round(r.cost * 100) / 100 || r.cost,   // only a real 0 is free
            least: r.energyIncomplete === true,
            approx: this._energyIsApproximate(r),
            // A plug that added nothing is not a charge.
            counts: r.energyAdded > 0 || r.endSoc > r.startSoc
        };
    },

    // The mark keeps "~" before the figure in Arabic and Hebrew.
    ABOUT: '\u200e~',

    _marked(text, f) {
        return f.least ? this._cs('at_least', { value: text }) : f.approx ? this.ABOUT + text : text;
    },

    _costText(value, currency, f) {
        return value === 0 ? this._cs('free') : this._marked(this._money(value, currency), f);
    },

    /** Each figure carries the marks of the charges it is made of, and no others. */
    _sum(rows) {
        const sum = { n: 0, priced: 0, kwh: 0, energy: { least: false, approx: false }, money: {},
            avg: { cost: 0, kwh: 0, approx: false }, unreadable: false };
        const add = (marks, f) => {
            marks.least = marks.least || f.least;
            marks.approx = marks.approx || f.approx;
        };
        rows.forEach((r) => {
            const f = this._fig(r);
            if (f.counts) {
                sum.n++;
                if (f.cost != null) sum.priced++;
            }
            if (f.cost != null) {
                const currency = r.currency || this.currency || '$';
                const money = sum.money[currency] = sum.money[currency] || { value: 0, least: false, approx: false };
                money.value += f.cost;
                add(money, f);
                if (f.kwh) {
                    sum.avg.cost += f.cost;
                    sum.avg.kwh += f.kwh;
                    // A ratio of two lower bounds is no bound: it is only approximate.
                    sum.avg.approx = sum.avg.approx || f.approx || f.least;
                }
            }
            if (f.kwh) {
                sum.kwh += f.kwh;
                add(sum.energy, f);
            }
            sum.unreadable = sum.unreadable || r.powerDataQuality === 'poisoned';
        });
        return sum;
    },

    /** plural() has no English fallback for a language the sheets have not reached yet; t() has. */
    _simpleCount(n) {
        const text = BYD.i18n.plural('charge.simple.count', n);
        return text === 'charge.simple.count' ? this._cs(n === 1 ? 'count.one' : 'count.other', { count: n }) : text;
    },

    /** The saved place it was made at. Not simply the one that priced it: a default price also covers charges elsewhere. */
    _owner(r) {
        return this._sessionTariffOwner(r);
    },

    _place(r) {
        const saved = this._tariffById(this._owner(r));
        return (saved && saved.label) || r.placeLabel || (this.tariffs.length ? '' : r.tariffLabel) || '';
    },

    // ==================== BLOCKS ====================

    renderSimple() {
        if (!this._simpleOn() || !document.getElementById('chNote')) return;
        const read = !!(this._configCar && this._tariffsCar), summary = this.summaryCache;
        const live = (!this._liveCopy && summary && summary.live) || {};
        const rows = this._rowsKey === this._periodKey() ? this.sessions : null;
        const open = live.charging ? this._openRow() : null;
        document.querySelectorAll('.cs-cfg').forEach((card) => card.classList.toggle('is-read', read));
        this._simpleNote(live, rows);
        this._simpleNow(live, open);
        this._simpleBattery(live);
        if (!this._monthOn) return;
        if (this.currentSessionId != null) this._simpleDetail(live);
        const name = new Date(this._month).toLocaleDateString(BYD.i18n.getLang(), { month: 'long', year: 'numeric' });
        this._simpleMonthCard(rows, open, name, read);
        this._simpleList(rows, open);
        // No count: the car's also has the plugs that added nothing, which the month leaves out.
        const all = (summary && summary.lifetimeEnergyKwh) || 0;
        this._show('chAll', all > 0);
        if (all > 0) {
            const marks = { least: summary.lifetimeIncompleteSessions > 0, approx: summary.lifetimeEstimatedSessions > 0 };
            this._simpleHtml('chAllValue', this._facts([this._marked(this._num(all, 0), marks) + ' kWh']));
        }
        this._setText('chExportText', this._cs('export', { month: name }));
    },

    _show(id, on) {
        document.getElementById(id).classList.toggle('ts-off', !on);
    },

    /** Facts on one line: it breaks between two, never inside one, and in Arabic and Hebrew they do not run together. */
    _facts(facts) {
        return facts.filter(Boolean).map((f) => '<bdi>' + this._esc(f.replace(/ /g, '\u00a0')) + '</bdi>').join('\u00a0· ');
    },

    /** Only what changed: a redraw would drop the keyboard focus and a tap under way. */
    _simpleHtml(id, html) {
        const el = document.getElementById(id);
        if (el._simpleHtml !== html) el.innerHTML = el._simpleHtml = html;
    },

    /** What stops the page, with the button that fixes it. */
    _simpleNote(live, rows) {
        const off = this._configCar && !this._liveCopy && this._configBaseline.enabled === false;
        const key = this._listFailed ? (rows ? 'refresh_failed' : 'load_failed') : off ? (live.charging ? 'off_live' : 'off') : '';
        this._show('chNote', !!key);
        if (!key) return;
        const button = document.getElementById('chNoteBtn');
        this._setText('chNoteText', this._cs(key));
        button.textContent = this._listFailed ? BYD.i18n.t('common.retry') : this._cs('turn_on');
        button.disabled = !!this._turningOn;
        button.onclick = () => { if (this._listFailed) this._restartVisibleRefresh(true); else this._turnOn(); };
    },

    /** Only what the car answered counts; a rate being typed stays unsaved. */
    _turnOn() {
        if (this._turningOn || this._configWriting) return;
        this._turningOn = true;
        this._drawSimple();
        fetch('/api/charging/config', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ enabled: true }) })
            .then((r) => r.json().then((d) => { if (!r.ok || !d || d.success !== true) throw new Error('rejected'); }))
            .then(() => {
                this._configBaseline.enabled = true;
                this._setVal('chargingEnabled', true, true);
                this._refreshConfigDirty();
                this.loadConfig();
                this._loadCurrentLivePair();
            }).catch(() => this._toast(this._cs('turn_on_failed'), 'error'))
            .then(() => {
                this._turningOn = false;
                this._drawSimple();
            });
    },

    /** The charge under way, its cost first. Tappable once it has its recorded row. */
    _simpleNow(live, open) {
        this._show('chNow', !!live.charging);
        if (!live.charging) return;
        const row = open || {}, f = this._fig(row), place = open ? this._place(open) : '';
        const kwh = f.kwh || (row.powerDataQuality !== 'poisoned' && live.sessionKwh > 0 ? live.sessionKwh : 0);
        const energy = { least: f.least || live.sessionEnergyIncomplete === true, approx: f.approx || this._energyIsApproximate(live) };
        const added = kwh ? this._cs('added', { kwh: this._marked(this._num(kwh, 1), energy) }) : '';
        const cost = f.cost != null ? this._cs('so_far', { cost: this._costText(f.cost, row.currency, energy) }) : '';
        const cell = (value) => '<div class="ts-cell"><b>' + this._esc(value) + '</b></div>';
        const cells = [];
        const done = !live.full && this._chargingCompletion(live);
        if (done) cells.push(cell(done.secondary || this._cs('left', { duration: done.primary })));
        if (cost && added) cells.push(cell(added));
        this._simpleHtml('chNowWhere', this._esc(this._cs('charging')) + (place ? ' · <span class="cs-location">' + this._esc(place) + '</span>' : ''));
        this._setText('chNowTitle', cost || added || this._cs('charging'));
        this._simpleHtml('chNowCells', cells.join(''));
        const button = document.getElementById('chNowBtn');
        button.disabled = !open;
        button.onclick = () => this.showDetail(open.id);
    },

    /** Live values only: an old level would read as the level now. */
    _simpleBattery(live) {
        const state = live.fault ? 'fault' : live.full ? 'full' : live.plugged && !live.charging ? 'plugged' : '';
        const text = (value, cls) => '<span' + (cls ? ' class="' + cls + '"' : '') + '>' + this._esc(value) + '</span>';
        const parts = [], soc = live.socPercent, soh = live.sohPercent;
        if (soc != null && soc >= 0 && soc <= 100) {
            parts.push('<b>' + Math.round(soc) + '%</b><span class="cs-bar" aria-hidden="true"><i style="width:' + Math.round(soc) + '%"></i></span>');
        }
        if (state) parts.push(text(this._cs(state), 'cs-state is-' + state));
        if (live.rangeKm != null && live.rangeKm >= 0) {
            parts.push(text(this._cs(this.isPhev ? 'range_left_electric' : 'range_left', { distance: this._dist(live.rangeKm) })));
        }
        // A hybrid at exactly 100% may show the estimator's starting value.
        if (soh > 0 && soh <= 100 && !(this.isPhev && Math.round(soh) === 100)) {
            parts.push(text(this._cs('health', { value: Math.round(soh) + '%' })));
        }
        this._show('chBattery', parts.length > 0);
        this._simpleHtml('chBattery', parts.join(''));
    },

    _simpleMonthCard(rows, open, name, read) {
        const summary = this.summaryCache, current = this._month >= this._thisMonth();
        this._setText('chMonth', name);
        const prev = document.getElementById('chPrev'), next = document.getElementById('chNext');
        prev.disabled = this._older === false || !!(summary && summary.lifetimeSessions === 0);
        if (current && document.activeElement === next) prev.focus();
        next.disabled = current;
        if (!rows) {
            this._simpleHtml('chMonthBody', this._listFailed ? '' : '<div class="ch-skeleton-card"></div>');
            return;
        }
        const closed = rows.filter((r) => !r.inProgress), sum = this._sum(closed);
        const currencies = Object.keys(sum.money).sort((a, b) => sum.money[b].value - sum.money[a].value).slice(0, 3);
        // A charge counts in the month it began in, once it has ended.
        const pending = closed.length < rows.length || !!open && open.startTime >= this._rangeFrom && open.startTime <= this._rangeTo;
        const line = (key, vars) => '<p class="cs-line">' + this._esc(this._cs(key, vars)) + '</p>';
        let html = '';
        if (!sum.n && !currencies.length) {
            if (!pending) html = '<p class="ts-empty">' + this._esc(summary && summary.lifetimeSessions === 0 ? this._cs('first') : this._cs('none', { month: name })) + '</p>';
        } else {
            const cell = (value, label, cls) => '<div class="ts-cell' + (cls ? ' ' + cls : '') + '"><b>' + value + '</b><span>' + this._esc(label) + '</span></div>';
            const cells = [];
            if (currencies.length) {
                // Two currencies have no sum: one line each.
                cells.push(cell(currencies.map((c) => this._esc(this._costText(sum.money[c].value, c, sum.money[c]))).join('<br>'),
                    sum.priced < sum.n ? this._cs('priced', { priced: sum.priced, total: sum.n }) : this._cs('cost'), 'cs-total'));
            } else if (read && !(this.electricityRate > 0)) {
                cells.push('<div class="ts-cell cs-total"><button type="button" class="btn btn-secondary" onclick="CHARGING.simplePrice()">' + this._esc(this._cs('set_price')) + '</button></div>');
            } else {
                cells.push(cell(this._esc(this._cs('no_price')), this._cs('cost'), 'cs-total'));
            }
            if (currencies.length === 1 && sum.avg.kwh > 0) {
                cells.push(cell(this._esc(this._marked(this._money(sum.avg.cost / sum.avg.kwh, currencies[0]), sum.avg)), this._cs('average')));
            }
            cells.push(cell((sum.kwh ? this._esc(this._marked(this._num(sum.kwh, 0), sum.energy)) : '--') + '\u00a0<small>kWh</small>', this._simpleCount(sum.n)));
            html = '<div class="ts-cells cs-figures">' + cells.join('') + '</div>';
        }
        if (sum.unreadable) html += line('unreadable');
        if (rows.length >= this.SIMPLE_LIMIT) html += line('capped');
        if (pending) html += line('current');
        if (currencies.length < 2) html += this._simpleSplit(closed);
        this._simpleHtml('chMonthBody', html);
    },

    /** Where the money went: up to three saved places, then "Other". Only when there are two groups to tell apart. */
    _simpleSplit(rows) {
        const owner = (r) => this._owner(r), total = (s) => Object.keys(s.money).reduce((n, c) => n + s.money[c].value, 0);
        const used = (s) => s.n > 0 || Object.keys(s.money).length > 0;
        const ids = rows.map(owner).filter((id, i, all) => id && all.indexOf(id) === i);
        const places = ids.map((id) => ({ id: id, sum: this._sum(rows.filter((r) => owner(r) === id)) }))
            .filter((p) => used(p.sum)).sort((a, b) => total(b.sum) - total(a.sum)).slice(0, 3);
        const shown = places.map((p) => p.id);
        const other = this._sum(rows.filter((r) => shown.indexOf(owner(r)) < 0));
        if (!places.length || places.length + (used(other) ? 1 : 0) < 2) return '';
        const part = (name, cls, sum) => {
            const currency = Object.keys(sum.money)[0];
            const cost = currency ? this._costText(sum.money[currency].value, currency, sum.money[currency]) : this._cs('no_price');
            const what = this._facts([sum.kwh ? this._marked(this._num(sum.kwh, 0), sum.energy) + ' kWh' : '',
                currency && sum.priced < sum.n ? this._cs('priced', { priced: sum.priced, total: sum.n }) : this._simpleCount(sum.n)]);
            return '<div class="cs-part"><b class="cs-name' + cls + '">' + this._esc(name) + '</b><span>' + what + '</span><b>' + this._esc(cost) + '</b></div>';
        };
        return places.map((p) => part(this._locationTariffLabel(p.id), ' cs-location', p.sum)).join('')
            + (used(other) ? part(this._cs('other'), '', other) : '');
    },

    _simpleList(rows, open) {
        if (!rows) {
            this._simpleHtml('chList', this._listFailed ? '' : '<div class="ch-skeleton-card"></div>');
            return;
        }
        const lang = BYD.i18n.getLang(), days = {};
        rows.filter((r) => !open || r.id !== open.id).forEach((r) => {
            const day = new Date(r.startTime).toLocaleDateString(lang, { weekday: 'long', month: 'short', day: 'numeric' });
            (days[day] = days[day] || []).push(r);
        });
        this._simpleHtml('chList', Object.keys(days).map((day) => '<h3 class="day-header">' + this._esc(day) + '</h3><div class="card ts-day">'
            + days[day].map((r) => this._simpleRow(r)).join('') + '</div>').join(''));
        document.getElementById('chList').onclick = (e) => {
            const row = e.target.closest('.ts-row');
            if (row) this.showDetail(Number(row.getAttribute('data-id')));
        };
    },

    /** One line of the month's statement: when, where, what came in, what it cost. */
    _simpleRow(r) {
        const f = this._fig(r), what = [], place = this._place(r);
        if (f.kwh) what.push(this._marked(this._num(f.kwh, 1), f) + ' kWh');
        else if (!f.counts) what.push(this._cs('nothing_added'));
        if (r.startSoc != null && r.endSoc != null) what.push(this._socRangeText(r));
        if (!r.inProgress && r.durationMinutes != null) what.push(this._fmtDuration(r.durationMinutes));
        const cost = f.cost != null ? this._costText(f.cost, r.currency, f) : f.counts ? this._cs('no_price') : '';
        return '<button type="button" class="ts-row" data-id="' + this._esc(r.id) + '"><span class="ts-time">' + this._esc(this._fmtClock(r.startTime)) + '</span>'
            + '<b class="cs-place' + (place ? ' cs-location' : '') + '">' + this._esc(place || this._cs(this._typeKind(r) === 'dc' ? 'fast_charge' : 'charge')) + '</b>'
            + '<span class="cs-what">' + this._facts(what) + '</span>'
            + '<b class="ts-cost' + (f.cost == null ? ' cs-muted' : '') + '">' + this._esc(cost) + '</b>' + this.SIMPLE_CHEVRON + '</button>';
    },

    // ==================== ONE CHARGE ====================

    /** From showDetail: a charge opens at its top, with "More details" closed. */
    _simpleDetailOpen() {
        this._detailCar = null;
        this._detailFailed = false;
        this._curves = null;
        this._detailMore = false;
        if (this._monthOn) window.scrollTo(0, 0);
        this._drawSimple();
    },

    simpleMore() {
        this._detailMore = !this._detailMore;
        this.renderSimple();
    },

    /** The cost first, then what came in and how fast; power is live while the charge runs. */
    _simpleDetail(live) {
        const r = this._currentDetailSession;
        const now = !!r && r.inProgress === true && r.chargingNow !== false && live.charging === true;
        // Changing or deleting needs the finished charge as the car has it, not a saved copy or a list row.
        const writable = !!r && !r.inProgress && r.endTime > 0 && this._detailCar === this.currentSessionId && !this._liveCopy;
        document.getElementById('chPager').classList.toggle('is-none', this._sessionPagerIndex(this._displayedSessions()) < 0);
        document.getElementById('chargingDetail').classList.toggle('cs-more', !!this._detailMore);
        document.getElementById('chMoreBtn').setAttribute('aria-expanded', this._detailMore ? 'true' : 'false');
        this._show('chDetailFail', !!this._detailFailed);
        this._show('chDetailCard', !!r);
        this._show('chDetailMore', !!r);
        this._show('chDetailDelete', writable);
        if (!r) {
            // showDetail leaves the previous charge's words in place.
            this._setText('detailTitle', '');
            this._showCard('detailQualityWarning', false);
            this._showCard('detailLivePill', false);
            return;
        }
        const f = this._fig(r), usable = r.powerDataQuality !== 'poisoned';
        const cell = (label, value, sub) => value ? '<div class="ts-cell"><b><bdi>' + this._esc(value) + '</bdi></b><span>' + this._esc(this._cs(label)) + '</span>'
            + (sub ? '<span class="cs-location">' + this._esc(sub) + '</span>' : '') + '</div>' : '';
        const km = (value) => value != null && value > 0 ? this._dist(value) : '';
        const kw = (value) => value > 0 ? this._num(value, 1) + ' kW' : '';
        const soc = this._socRangeText(r), kind = this._typeKind(r);
        const range = usable ? km(r.rangeGained) : '';
        let power = usable && !r.inProgress ? kw(r.avgPower) : '';
        if (now) {
            power = live.powerSource === 'nominalPlaceholder' ? '' : kw(live.powerKw);
            if (power && live.isEstimated) power = this.ABOUT + power;
        }
        const figures = cell('detail_cost', f.cost != null ? this._costText(f.cost, r.currency, f) : '')
            + cell('energy_added', f.kwh ? this._marked(this._num(f.kwh, 1), f) + ' kWh' : '')
            + cell(now ? 'time_so_far' : 'duration', r.durationMinutes != null ? this._fmtDuration(r.durationMinutes) : '')
            + cell('battery', soc === '--' ? '' : soc)
            // Always an estimate.
            + cell('range_added', range && (f.least ? this._cs('at_least', { value: range }) : this.ABOUT + range))
            + cell(now ? 'power_now' : 'avg_power', power)
            + cell('charger', kind === 'unk' ? '' : this._cs(kind === 'dc' ? 'charger_fast' : 'charger_normal'))
            // Worked out from a typed cost and a part of the energy, it would be too high.
            + cell('detail_price', usable && !(f.least && !r.tariffId) && r.electricityRate > 0 ? this._money(r.electricityRate, r.currency) : '', r.tariffLabel);
        this._simpleHtml('chDetailFigures', figures);

        const line = (key) => '<p class="cs-line">' + this._esc(this._cs(key)) + '</p>';
        const button = (cls, call, text) => '<button type="button" class="' + cls + '" onclick="CHARGING.' + call + '()">' + this._esc(text) + '</button>';
        const place = this._place(r) || this._locationLabel(r);
        let under = r.energyIncomplete === true ? line('part_missing') : '';
        if (figures.indexOf('<bdi>' + this.ABOUT) >= 0) under += line('estimated');
        const buttons = (writable ? button('btn btn-secondary', 'editCost', this._cs(f.cost == null ? 'add_cost' : 'change_cost')) : '')
            + (place && r.lat != null && r.lng != null ? button('btn btn-secondary', 'openSessionMap', BYD.i18n.t('charge.view_on_map')) : '');
        if (place || buttons) under += '<div class="cs-where"><b class="cs-location">' + this._esc(place) + '</b>' + buttons + '</div>';
        this._simpleHtml('chDetailUnder', under);

        const temp = r.tempAvg != null ? r.tempAvg : r.tempHigh;
        this._simpleHtml('chDetailFacts', cell('peak', kw(this._displayPeakKw(r)))
            + cell('temp', temp != null ? Math.round(temp) + '°C' : '')
            + cell('odometer', km(r.startOdometerKm))
            + cell('since', this._kmSinceLastCharge(r) != null ? this._dist(this._kmSinceLastCharge(r)) : '')
            + cell('to_full', now && live.timeToFullMin > 0 ? this._fmtDuration(live.timeToFullMin) : '')
            // Only a reason that has words: a raw code says nothing to a driver.
            + cell('ended', r.stopSource ? this._t('charge.stop_source_' + r.stopSource.replace(/-/g, '_'), '') : ''));
        this._simpleCurves(r);
    },

    /** The two classic charts, only those with a curve; nothing is claimed while they load. */
    _simpleCurves(r) {
        const samples = this.samplesCache || [];
        const power = this._powerCurveValueCount(this._powerCurvePoints(samples)) > 1;
        const temps = this._temperaturePoints(samples).length > 1;
        document.getElementById('chPowerCard').classList.toggle('is-none', !power);
        document.getElementById('chTempCard').classList.toggle('is-none', !temps);
        // Read while the charge runs, a curve that is not there yet is not a missing one.
        if (r.inProgress && this._curves === 'ok') this._curves = null;
        let note = '';
        if (this._curves === 'failed') note = 'curves_failed';
        // The car drops the curves after 60 days.
        else if (this._curves === 'ok' && !power && !temps) note = r.startTime < Date.now() - 60 * 86400000 ? 'curves_old' : 'no_curves';
        this._setText('chDetailCurves', note ? this._cs(note) : '');
        // A canvas drawn while hidden has no size: draw when shown.
        if (!this._detailMore) this._curvesDrawn = null;
        else if (this._curvesDrawn !== samples) {
            this._curvesDrawn = samples;
            this._renderDetailCharts(samples);
        }
    },

    /** Not scrollIntoView: Chrome 58 can only put it at the very top, under the "Back to classic" strip. */
    _bringUp(el) {
        window.scrollBy(0, el.getBoundingClientRect().top - 140);
    },

    simplePrice() {
        const input = document.getElementById('rateInput'), folded = input.closest('.card.is-collapsed');
        if (folded) folded.querySelector('.card-header').click();
        // Hidden, so not focusable, until it has unfolded.
        setTimeout(() => { this._bringUp(input); input.focus(); }, folded ? 340 : 0);
    },

    // ==================== QUESTIONS AND EDITS ====================

    /** True when a dialog was opened instead; `again` runs on yes, and passes. */
    _simpleAsk(key, again) {
        if (this._agreed) return false;
        BYD.utils.confirmDialog({ title: this._cs(key + '_title'), body: this._cs(key + '_body'), confirmLabel: this._cs(key + '_yes'),
            cancelLabel: BYD.i18n.t('common.cancel'), danger: true }).then((yes) => {
            if (!yes) return;
            this._agreed = true;
            again();
            this._agreed = false;
        });
        return true;
    },

    /** Turning recording off ends the record of a charge under way: ask the car, not the page, whether there is one. */
    _simpleHoldSave() {
        if (this._agreed || !this._simpleOn()) return false;
        if (this._holding) return true;
        this._holding = true;
        const save = () => {
            this._agreed = true;
            this.saveSettings();
            this._agreed = false;
        };
        this._fetchJson('/api/charging/summary?days=7').then((d) => {
            const summary = this._payload(d, 'summary', false, true);
            if (!summary || !summary.live || d.savedCopy) throw new Error('unknown');
            // The switch may have been put back meanwhile.
            if (this._dirtyConfigBody().enabled !== false || !summary.live.charging) save();
            else this._simpleAsk('stop', save);
        }).catch(() => this._toast(BYD.i18n.t('charge.save_failed'), 'error')).then(() => { this._holding = false; });
        return true;
    },

    _editorValues() {
        return JSON.stringify([this._getStr('tariffLabelInput'), this._getStr('tariffAcRateInput'), this._getStr('tariffDcRateInput'),
            this._getStr('tariffRadiusInput'), this._tariffPinDraft]);
    },

    /** Another place, or "Add", would drop what was typed without a word. */
    _simpleEditorBusy() {
        const editor = document.getElementById('tariffEditor');
        if (!this._simpleOn() || editor.style.display === 'none' || this._editorValues() === this._editorOpened) return false;
        this._toast(this._cs('finish_place'), 'error');
        this._bringUp(editor);
        return true;
    },

    _simpleEditorOpen(tariff) {
        this._editorOpened = this._editorValues();
        // Simple shows the distance only when it was changed from the usual one.
        document.getElementById('chRadiusRow').classList.toggle('is-default',
            !tariff || !tariff.radiusM || tariff.radiusM === this.TARIFF_DEFAULT_RADIUS_M);
    }
});
