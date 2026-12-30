/**
 * OverDrive - Storage settings page (storage.html)
 * Every storage option in one place: surveillance events, drive recordings,
 * trip telemetry, factory dashcam (BYD DVR) clean-up and trip recovery.
 * Ported from surveillance.js, recording.js and trips.js: same endpoints,
 * availability rules, toasts and revert-on-failure. ES2017 / Chrome 58.
 */

window.BYD = window.BYD || {};

BYD.storagePage = {
    // Staged picks. Apply commits only the fields that differ from `saved`.
    config: {
        surveillanceStorageType: 'INTERNAL',
        surveillanceLimitMb: 500,
        recordingsStorageType: 'INTERNAL',
        recordingsLimitMb: 500,
        tripsStorageType: 'INTERNAL',
        tripsLimitMb: 500
    },
    saved: {},
    _fields: {
        surveillance: ['surveillanceStorageType', 'surveillanceLimitMb'],
        recordings: ['recordingsStorageType', 'recordingsLimitMb'],
        trips: ['tripsStorageType', 'tripsLimitMb']
    },
    // Nothing is editable before the payload that owns it has landed.
    _loaded: { settings: false, trips: false },
    volumes: {
        sdCardAvailable: false,
        sdCardPath: '',
        sdCardFreeSpace: 0,
        sdCardTotalSpace: 0,
        usbAvailable: false,
        usbFreeSpace: 0,
        usbTotalSpace: 0,
        internalFreeSpace: 0,
        internalTotalSpace: 0,
        // Per-volume slider ceilings for surveillance + recordings (live StatFs).
        maxLimitMb: 100000,
        maxLimitMbSdCard: 100000,
        maxLimitMbUsb: 100000
    },
    survInfo: { activeType: null, path: '' },
    recInfo: { activeType: null, path: '', effectiveLimitMb: 0 },
    // Last full /api/trips/storage payload (slider ceilings) and its usage figures.
    tripMeta: null,
    tripUsage: null,
    stats: null,
    // Combined-limit advisory (shared/storage-budget.js): rendered, never enforced.
    budget: [],
    // SD and USB share the USB power rail: with it asleep while parked,
    // surveillance can't write to either.
    keepUsbPowerOnAccOff: true,

    cdrInfo: null,
    cdrConfig: {
        enabled: false,
        reservedSpaceMb: 2000,
        protectedHours: 24,
        minFilesKeep: 10
    },
    _cdrReady: false,
    _cdrWritesPending: 0,
    _cdrWriteVersion: 0,
    _cdrTogglePending: false,
    _cdrCleanupPending: false,
    _cdrSaveTimer: null,
    _cdrDirty: {},
    _cdrLoading: null,

    _hydrated: false,
    _writeQueue: Promise.resolve(),
    _applying: false,
    _applyVersion: 0,
    _readSeq: {},
    _inflight: {},
    _indexDown: false,
    _statsSkip: 0,
    _warmingPollTimer: null,
    _warmingPollAttempt: 0,
    _pollTimer: null,
    _lastResume: 0,
    _recoverRunning: false,
    _sdFormatPollTimer: null,
    _sdFormatPolling: false,
    _sdFormatEligible: false,
    _sdFormatChecking: false,
    _sdFormatCheckedKey: null,
    _sdFormatEligibilitySeq: 0,
    _sdFormatRetryable: false,

    // ==================== Helpers ====================

    _el(id) {
        return document.getElementById(id);
    },

    _setText(id, text) {
        const el = document.getElementById(id);
        if (el) el.textContent = text;
    },

    _setFill(id, pct) {
        const el = document.getElementById(id);
        if (el) el.style.width = pct + '%';
    },

    /** t() with a fallback for missing keys (t returns the key itself then). */
    _tr(key, vars, fallback) {
        const v = (BYD.i18n && BYD.i18n.t) ? BYD.i18n.t(key, vars) : null;
        if (v != null && v !== key) return v;
        if (fallback != null) return fallback;
        return v == null ? '' : v;
    },

    _toast(msg, type) {
        if (BYD.utils && BYD.utils.toast) BYD.utils.toast(msg, type);
    },

    formatSize(bytes) {
        if (bytes >= 1000000000) return this._sizeUnit('GB', bytes / 1000000000);
        if (bytes >= 1000000) return this._sizeUnit('MB', bytes / 1000000);
        if (bytes >= 1000) return this._sizeUnit('KB', bytes / 1000);
        return this._tr('storage.unit_b', { n: bytes }, bytes + ' B');
    },

    /** One-decimal size with the catalog unit and the app language's decimal ("12,3 Go"). */
    _sizeUnit(unit, value) {
        let n;
        try {
            n = value.toLocaleString(BYD.i18n.getLang(),
                { minimumFractionDigits: 1, maximumFractionDigits: 1, useGrouping: false });
        } catch (e) {
            n = value.toFixed(1);
        }
        return this._tr('storage.unit_' + unit.toLowerCase(), { n: n }, n + ' ' + unit);
    },

    _fmtMb(mb) {
        if (!(mb >= 1000)) return this._tr('recording.unit_mb', { n: mb });
        let n;
        try {
            n = (mb / 1000).toLocaleString(BYD.i18n.getLang(), { maximumFractionDigits: 1, useGrouping: false });
        } catch (e) {
            n = String(Math.round(mb / 100) / 10);
        }
        return this._tr('recording.unit_gb', { n: n });
    },

    _enqueueWrite(task) {
        const run = () => task();
        const next = this._writeQueue.then(run, run);
        this._writeQueue = next.catch(() => {});
        return next;
    },

    async _postJson(url, body, onError) {
        return this._enqueueWrite(async () => {
            try {
                const resp = await fetch(url, {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify(body)
                });
                const data = await resp.json();
                if (!resp.ok || !data || data.success !== true) {
                    const error = new Error(data && data.error ? data.error : 'Request rejected');
                    error.fromCar = !!(data && data.error);
                    throw error;
                }
                return data;
            } catch (e) {
                console.warn('Storage settings POST failed (' + url + '):', e);
                if (onError) onError(e);
                return null;
            }
        });
    },

    /**
     * GET + apply. Only the newest read of an endpoint paints; the periodic
     * tick shares an in-flight read instead of stacking requests on a slow daemon.
     */
    _read(name, url, apply, shareInflight) {
        if (shareInflight && this._inflight[name]) return this._inflight[name];
        const seq = (this._readSeq[name] || 0) + 1;
        this._readSeq[name] = seq;
        const version = this._applyVersion;
        const p = fetch(url)
            .then(resp => resp.json())
            .then(data => seq === this._readSeq[name] && apply.call(this, data, version) === true)
            .catch(e => {
                console.warn('[Storage] ' + url + ' failed:', e);
                return false;
            })
            .then(ok => {
                if (this._inflight[name] === p) this._inflight[name] = null;
                return ok;
            });
        this._inflight[name] = p;
        return p;
    },

    // ==================== Dirty tracking ====================

    _sectionLoaded(section) {
        return section === 'trips' ? this._loaded.trips : this._loaded.settings;
    },

    _isDirty(section) {
        if (!this._sectionLoaded(section)) return false;
        const keys = this._fields[section];
        for (let i = 0; i < keys.length; i++) {
            if (this.config[keys[i]] !== this.saved[keys[i]]) return true;
        }
        return false;
    },

    _anyDirty() {
        return this._isDirty('surveillance') || this._isDirty('recordings') || this._isDirty('trips');
    },

    _commit(section) {
        const keys = this._fields[section];
        for (let i = 0; i < keys.length; i++) this.saved[keys[i]] = this.config[keys[i]];
    },

    _revert(section) {
        const keys = this._fields[section];
        for (let i = 0; i < keys.length; i++) {
            if (this.saved[keys[i]] !== undefined) this.config[keys[i]] = this.saved[keys[i]];
        }
    },

    /**
     * A read may adopt server picks only for a clean section, and only if no
     * Apply started since the read did — otherwise a stale response would snap
     * a just-saved or in-progress value back (see recording.js loadStorageSettings).
     */
    _canAdopt(section, version) {
        if (!this._sectionLoaded(section)) return true;
        return version === this._applyVersion && !this._applying && !this._isDirty(section);
    },

    /** Edits wait for hydration and for any Apply in flight (snap back to the model). */
    _editable(source) {
        if (!this._hydrated || !this._loaded[source]) return false;
        if (this._applying || this._simpleBusy) {
            this.renderAll();
            return false;
        }
        return true;
    },

    markChanged() {
        const dirty = this._anyDirty();
        const btn = this._el('btnApply');
        if (btn) {
            btn.disabled = !dirty || this._applying || this._simpleBusy;
            btn.classList.toggle('has-changes', dirty);
            // The new interface shows the bar only then.
            if (btn.parentNode && btn.parentNode.classList) btn.parentNode.classList.toggle('has-changes', dirty);
            if (document.body) document.body.classList.toggle('st-unsaved', dirty);
        }
        const markers = {
            storageUnsaved: 'surveillance',
            recStorageUnsaved: 'recordings',
            tripStorageUnsaved: 'trips'
        };
        Object.keys(markers).forEach(id => {
            const el = this._el(id);
            if (el) el.classList.toggle('show', this._isDirty(markers[id]));
        });
    },

    // ==================== Init + refresh ====================

    async init() {
        // Each Storage page opening gets one fresh eligibility check.
        this._sdFormatCheckedKey = null;
        this._sdFormatEligible = false;
        this._sdFormatChecking = false;
        this._sdFormatRetryable = false;
        this._sdFormatEligibilitySeq++;
        this.renderAll();
        // Before the reads below: a page with a handler is refreshed in place, never reloaded.
        if (!this._reconnectBound && window.BYD && BYD.offline && typeof BYD.offline.onReconnect === 'function') {
            this._reconnectBound = true;
            BYD.offline.onReconnect(() => this._refreshAfterReconnect());
        }
        // The interface mode can land after the first reads, which then asked for no sizes per place.
        if (!this._uiModeBound && this._el('stSimple')) {
            this._uiModeBound = true;
            window.addEventListener('od:ui-mode', () => { this.loadStorageStats(); this.markChanged(); this.renderSimple(); });
        }
        // Usage figures can lag while the recordings index warms up; they paint
        // when they land and don't hold the editable controls.
        this.loadStorageStats();
        const results = await Promise.all([
            this.loadStorageSettings(),
            this.loadTripStorage(),
            this.loadKeepUsbPower()
        ]);
        this._hydrated = true;
        this.renderAll();
        if (!results[0] || !results[1]) {
            this._toast(this._tr('errors.load_failed'), 'error');
        }
        // DVR status can recursively scan a slow SD card; its controls have
        // their own _cdrReady gate, so it loads after hydration.
        if (this._cdrVisible()) this.loadCdrConfig();
        this._startPolling();
        this._resumeSdFormat();
        // A reconnect while the reads above were on their way: read again now (a banner that shows again gets its own).
        if (this._reconnectDuringInit) {
            this._reconnectDuringInit = false;
            if (!(BYD.offline && typeof BYD.offline.isActive === 'function' && BYD.offline.isActive())) this._refreshAfterReconnect();
        }
        // hydrate() rewrites [data-i18n] text on a language switch; repaint live values.
        if (BYD.i18n && typeof BYD.i18n.onChange === 'function') {
            BYD.i18n.onChange(() => {
                this.renderAll();
                this.updateCdrUI();
            });
        }
    },

    _startPolling() {
        if (this._pollTimer) return;
        this._pollTimer = setInterval(() => {
            if (document.visibilityState === 'hidden') return;
            this._tick();
        }, 10000);
        const resume = () => {
            if (document.visibilityState === 'hidden') return;
            // visibilitychange and focus fire together on a tab switch.
            const now = Date.now();
            if (now - this._lastResume < 2000) return;
            this._lastResume = now;
            this.loadKeepUsbPower();
            this._tick();
        };
        document.addEventListener('visibilitychange', resume);
        window.addEventListener('focus', resume);
        window.addEventListener('overdrive:resume', resume);
        this._resume = resume;
    },

    /** Every card reads again, and a format job the first load couldn't see takes over its controls again.
     *  While init reads: when it's done. */
    _refreshAfterReconnect() {
        if (!this._resume) { this._reconnectDuringInit = true; return; }
        this._resume();
        this._resumeSdFormat();
    },

    _tick() {
        this.loadStorageSettings(true);
        this.loadTripStorage(true);
        // Every 3rd tick while the recordings index is down (see recording.js).
        this._statsSkip = (this._statsSkip || 0) + 1;
        if (!this._indexDown || this._statsSkip % 3 === 0) {
            this.loadStorageStats(true);
        }
        if (this._cdrVisible()) this.loadCdrConfig(true);
        // The state line of the new interface says where a parked Sentry saves.
        if (this._simpleOn()) this.loadKeepUsbPower();
    },

    /** The new interface's block is on screen. */
    _simpleOn() {
        return !!this._el('stSimple') && document.documentElement.hasAttribute('data-od-ui');
    },

    loadStorageSettings(fromTick) {
        return this._read('settings', '/api/settings/storage', this._applySettingsPayload, fromTick).then(ok => {
            if (!ok && !this._loaded.settings) {
                this._settingsFailed = true;
                this.renderSimple();
            }
            return ok;
        });
    },

    _applySettingsPayload(data, version) {
        if (!data || !data.success) {
            this._settingsError = (data && data.code !== 'car_unreachable' && data.error) || '';
            return false;
        }
        for (const section of ['surveillance', 'recordings']) {
            if (this._canAdopt(section, version)) {
                const [typeKey, limitKey] = this._fields[section];
                this.config[typeKey] = data[typeKey] || 'INTERNAL';
                this.config[limitKey] = typeof data[limitKey] === 'number' ? data[limitKey] : 500;
                this._commit(section);
            }
        }
        this._loaded.settings = true;
        // Active = where clips land right now: internal while the picked SD/USB
        // is unmounted (often USB power off) or full.
        this.survInfo.activeType = data.surveillanceStorageTypeActive || this.saved.surveillanceStorageType;
        this.survInfo.path = data.surveillancePath || '';
        this.recInfo.activeType = data.recordingsStorageTypeActive || this.saved.recordingsStorageType;
        this.recInfo.path = data.recordingsPath || '';
        this.recInfo.effectiveLimitMb = data.recordingsEffectiveLimitMb || 0;

        const v = this.volumes;
        v.sdCardAvailable = data.sdCardAvailable || false;
        v.sdCardPath = data.sdCardPath || '';
        v.sdCardFreeSpace = data.sdCardFreeSpace || 0;
        v.sdCardTotalSpace = data.sdCardTotalSpace || 0;
        v.usbAvailable = data.usbAvailable || false;
        v.usbFreeSpace = data.usbFreeSpace || 0;
        v.usbTotalSpace = data.usbTotalSpace || 0;
        v.internalFreeSpace = data.internalFreeSpace || 0;
        v.internalTotalSpace = data.internalTotalSpace || 0;
        v.maxLimitMb = data.maxLimitMb || 100000;
        v.maxLimitMbSdCard = data.maxLimitMbSdCard || 100000;
        v.maxLimitMbUsb = data.maxLimitMbUsb || 100000;
        const restart = this._el('sdRestartEnabled');
        if (restart && !this._sdRestartPending) restart.checked = !!data.sdStuckRestart;
        if (this._el('sdRestartCard')) this._el('sdRestartCard').style.display = data.sdStuckRestartSupported ? '' : 'none';
        this.budget = data.storageBudget || [];
        this.renderAll();
        return true;
    },

    loadTripStorage(fromTick) {
        return this._read('trips', '/api/trips/storage', this._applyTripPayload, fromTick);
    },

    _applyTripPayload(data, version) {
        if (!data || !data.storage) return false;
        const s = data.storage;
        if (this._canAdopt('trips', version)) {
            this.config.tripsStorageType = s.storageType || 'INTERNAL';
            this.config.tripsLimitMb = typeof s.limitMb === 'number' ? s.limitMb : 500;
            this._commit('trips');
            // Ceilings follow full reads only: a volume remounting mid-response
            // can report a wrong ceiling (see trips.js _refreshBudgetOnly).
            this.tripMeta = s;
        }
        this._loaded.trips = true;
        this.tripUsage = {
            usedMb: Number(s.usedMb) || 0,
            unit: s.usedUnit || 'MB',
            count: s.tripsCount || 0,
            path: s.storagePath || ''
        };
        if (!this._loaded.settings) {
            const v = this.volumes;
            v.sdCardAvailable = !!s.sdCardAvailable;
            v.usbAvailable = !!s.usbAvailable;
            v.sdCardFreeSpace = s.sdCardFreeSpace || 0;
            v.sdCardTotalSpace = s.sdCardTotalSpace || 0;
            v.usbFreeSpace = s.usbFreeSpace || 0;
            v.usbTotalSpace = s.usbTotalSpace || 0;
        }
        if (s.storageBudget) this.budget = s.storageBudget;
        this.renderAll();
        return true;
    },

    loadKeepUsbPower() {
        return this._read('survConfig', '/api/surveillance/config', this._applySurvConfig, true);
    },

    _applySurvConfig(data) {
        if (!data || !data.success || !data.config) return false;
        this.keepUsbPowerOnAccOff = data.config.keepUsbPowerOnAccOff !== false;
        this._usbPowerKnown = true;
        this._sentryParks = data.config.enabled !== false && data.config.operatingMode !== 'onOnly';
        this._wakeOnly = data.config.keepUsbPowerControl === 'android_wake_only';
        this.renderSurveillance();
        this.renderSimple();
        return true;
    },

    loadStorageStats(fromTick) {
        // Sizes per place only for the bar of the new interface.
        const url = '/api/recordings/stats' + (this._simpleOn() ? '?volumes=1' : '');
        return this._read('stats', url, this._applyStats, fromTick);
    },

    _applyStats(data) {
        if (!data) return false;
        // Index down: the zeroed counters aren't authoritative, so show "--"
        // and let the poller back off.
        if (data.indexUnavailable) {
            this._indexDown = true;
            // Stop the obsolete warming retry; the regular tick handles recovery.
            if (this._warmingPollTimer) {
                clearTimeout(this._warmingPollTimer);
                this._warmingPollTimer = null;
            }
            this._warmingPollAttempt = 0;
            this.stats = null;
            this.renderSimple();
            ['survStorageUsed', 'survStorageLimit', 'storageUsed', 'storageLimit'].forEach(id => this._setText(id, '--'));
            this._setFill('survStorageFill', 0);
            this._setFill('storageFill', 0);
            return true;
        }
        if (!data.success) return false;
        this._indexDown = false;
        // Structured byType first; legacy flat fields for an older daemon.
        const t = data.byType;
        const sentry = t ? (t.sentry || {}) : { bytes: data.sentrySize, bytesFormatted: data.sentrySizeFormatted };
        const normal = t ? (t.normal || {}) : { bytes: data.normalSize };
        const proximity = t ? (t.proximity || {}) : { bytes: data.proximitySize };
        const replay = t ? (t.replay || {}) : { bytes: data.replaySize || 0 };
        const sentryBytes = sentry.bytes || 0;
        this.stats = {
            sentryBytes: sentryBytes,
            // Formatted here so the unit follows the app language; the server's text only for older payloads.
            sentryFormatted: sentry.bytes != null ? this.formatSize(sentryBytes)
                : (sentry.bytesFormatted || data.sentrySizeFormatted || this.formatSize(0)),
            // The recordings quota holds cam_*/dvr_* + replay_* + proximity_*,
            // matching the server-side reaper.
            byVolume: data.byVolume || null,
            recBytes: (normal.bytes || 0) + (replay.bytes || 0) + (proximity.bytes || 0),
            warming: (data.indexState && data.indexState.warming) ? data.indexState : null
        };
        this.renderUsage();
        this.renderSimple();
        // Index still building: one self-refresh timer with backoff (2s → 10s cap).
        if (this._warmingPollTimer) {
            clearTimeout(this._warmingPollTimer);
            this._warmingPollTimer = null;
        }
        if (this.stats.warming) {
            const attempt = Math.min(this._warmingPollAttempt || 0, 8);
            const delay = Math.min(2000 * Math.pow(2, attempt), 10000);
            this._warmingPollAttempt = (this._warmingPollAttempt || 0) + 1;
            this._warmingPollTimer = setTimeout(() => {
                this._warmingPollTimer = null;
                this.loadStorageStats();
            }, delay);
        } else {
            this._warmingPollAttempt = 0;
        }
        return true;
    },

    // ==================== Rendering ====================

    renderAll() {
        this.renderVolumes();
        this.renderSurveillance();
        this.renderRecordings();
        this.renderTrips();
        this.renderUsage();
        this.updateCdrVisibility();
        this.markChanged();
        this.renderSimple();
    },

    /** Summary tile: free / total per volume. */
    renderVolumes() {
        const v = this.volumes;
        const known = this._loaded.settings || this._loaded.trips;
        // Internal figures only come with /api/settings/storage.
        this._paintVolume('Int', this._loaded.settings, true, v.internalFreeSpace, v.internalTotalSpace, null);
        const formatCard = this._el('sdFormatCard');
        // Show the refusal even without a mounted card (including DiLink 100).
        if (formatCard) formatCard.style.display = known ? '' : 'none';
        const formatButton = this._el('sdFormatButton');
        // Only card discovery/path/capacity changes trigger a new preview.
        // The 10-second page poll must not call /format/target repeatedly.
        const key = v.sdCardAvailable
            ? 'present:' + v.sdCardPath + ':' + v.sdCardTotalSpace
            : 'absent';
        if (known && key !== this._sdFormatCheckedKey && !this._sdFormatPolling) {
            // Retire an in-flight preview if card identity changes beneath it.
            this._sdFormatEligibilitySeq++;
            this._sdFormatEligible = false;
            this._sdFormatChecking = false;
            this._sdFormatRetryable = false;
            this._sdFormatCheckedKey = key;
            this._checkSdFormatEligibility();
        }
        const retry = this._el('sdFormatRetryButton');
        if (retry) {
            retry.style.display = this._sdFormatRetryable && !this._sdFormatChecking
                && !this._sdFormatPolling ? '' : 'none';
            retry.disabled = this._sdFormatChecking || this._sdFormatPolling;
        }
        const formatLocked = !this._sdFormatEligible || this._sdFormatChecking || this._sdFormatPolling;
        if (formatButton) formatButton.disabled = formatLocked;
        const stopDvr = this._el('sdFormatStopDvr');
        if (stopDvr) stopDvr.disabled = formatLocked;
        this._paintVolume('Sd', known, v.sdCardAvailable, v.sdCardFreeSpace, v.sdCardTotalSpace,
            !known ? 'recording.sd_checking'
                : (v.sdCardAvailable ? 'recording.sd_card_available' : 'recording.sd_card_not_detected'));
        this._paintVolume('Usb', known, v.usbAvailable, v.usbFreeSpace, v.usbTotalSpace,
            !known ? 'recording.usb_checking'
                : (v.usbAvailable ? 'recording.usb_available' : 'recording.usb_not_detected'));
    },

    _paintVolume(name, known, available, free, total, textKey) {
        const dot = this._el('stVol' + name + 'Dot');
        if (dot) dot.className = 'sd-status-dot ' + (known && available ? 'online' : 'offline');
        if (textKey) this._setText('stVol' + name + 'Text', this._tr(textKey));
        const show = !!(known && available && total > 0);
        const freeEl = this._el('stVol' + name + 'Free');
        if (freeEl) {
            freeEl.textContent = show ? this._tr('recording.size_free', { size: this.formatSize(free) }) : '--';
            freeEl.style.display = (show || !known) ? '' : 'none';
        }
        this._setText('stVol' + name + 'Total', show ? this._tr('recording.size_total', { size: this.formatSize(total) }) : '');
        const bar = this._el('stVol' + name + 'Bar');
        if (bar) bar.style.display = show ? '' : 'none';
        if (show) {
            this._setFill('stVol' + name + 'Fill', Math.min(100, Math.max(0, Math.round((total - free) * 100 / total))));
        }
    },

    /** Selected segment, availability gating and tooltips for one location picker. */
    _paintTypeGroup(groupId, type, loaded, sdId, usbId, blockedTitle) {
        const group = this._el(groupId);
        if (group) {
            const btns = group.querySelectorAll('.btn-toggle');
            for (let i = 0; i < btns.length; i++) {
                const val = btns[i].getAttribute('data-value');
                btns[i].classList.toggle('active', val === type);
                btns[i].setAttribute('aria-pressed', val === type ? 'true' : 'false');
                if (val === 'INTERNAL') btns[i].disabled = !loaded;
            }
        }
        const v = this.volumes;
        const sd = this._el(sdId);
        if (sd) {
            sd.disabled = !loaded || !v.sdCardAvailable || !!blockedTitle;
            sd.title = blockedTitle || (v.sdCardAvailable ? '' : this._tr('recording.sd_card_unavailable'));
        }
        const usb = this._el(usbId);
        if (usb) {
            usb.disabled = !loaded || !v.usbAvailable || !!blockedTitle;
            usb.title = blockedTitle || (v.usbAvailable ? '' : this._tr('recording.usb_unavailable'));
        }
    },

    _paintSlider(sliderId, valueId, minId, maxId, limitMb, maxMb, loaded) {
        const slider = this._el(sliderId);
        if (slider) {
            slider.max = maxMb;
            slider.value = Math.min(limitMb, maxMb);
            slider.disabled = !loaded;
        }
        this._setText(valueId, limitMb === 0 ? this._tr('storage.no_limit', null, 'No Limit') : this._fmtMb(limitMb));
        const category = sliderId === 'survLimitSlider' ? 'surveillance' : (sliderId === 'recLimitSlider' ? 'recordings' : 'trips');
        const noLimit = this._el(category + 'NoLimit');
        if (noLimit) { noLimit.checked = limitMb === 0; noLimit.disabled = !loaded; }
        if (slider) slider.disabled = !loaded || limitMb === 0;
        this._setText(minId, this._fmtMb(100));
        this._setText(maxId, this._fmtMb(maxMb));
    },

    _maxFor(type) {
        switch (type) {
            case 'SD_CARD': return this.volumes.maxLimitMbSdCard;
            case 'USB': return this.volumes.maxLimitMbUsb;
            default: return this.volumes.maxLimitMb;
        }
    },

    /** Trips report their own ceilings (older daemons name the internal one maxLimitMbInternal). */
    _tripMaxFor(type) {
        const m = this.tripMeta;
        if (!m) return 100000;
        switch (type) {
            case 'SD_CARD': return m.maxLimitMbSdCard || 100000;
            case 'USB': return m.maxLimitMbUsb || 100000;
            default: return m.maxLimitMbInternal || m.maxLimitMb || 100000;
        }
    },

    _usbOffTitle() {
        if (this.keepUsbPowerOnAccOff !== false) return null;
        return this._tr('surveillance.storage_blocked_usb_off', null,
            'Turn "Keep USB powered" on to use SD/USB while parked');
    },

    renderSurveillance() {
        const c = this.config;
        const loaded = this._loaded.settings;
        this._paintTypeGroup('survStorageTypeBtns', c.surveillanceStorageType, loaded,
            'btnSurvSdCard', 'btnSurvUsb', this._usbOffTitle());

        const pathEl = this._el('survStoragePath');
        if (pathEl && this.survInfo.path) {
            pathEl.textContent = this._tr('surveillance.events_saved_to',
                { path: this.survInfo.path.replace('/storage/emulated/0/', '') });
        }

        // The saved SD/USB isn't where clips land (unmounted or full): say so,
        // or they silently go to internal.
        const fallbackEl = this._el('survStorageFallbackWarning');
        if (fallbackEl) {
            const configured = this.saved.surveillanceStorageType || 'INTERNAL';
            const active = this.survInfo.activeType || configured;
            if (loaded && configured !== 'INTERNAL' && active === 'INTERNAL') {
                const volName = configured === 'SD_CARD'
                    ? this._tr('events.storage_sd_card', null, 'SD card')
                    : this._tr('events.storage_usb', null, 'USB');
                fallbackEl.textContent = this._tr('surveillance.storage_fallback_warning', { volume: volName },
                    volName + ' unavailable — saving to internal storage');
                fallbackEl.style.display = 'block';
            } else {
                fallbackEl.style.display = 'none';
            }
        }

        this._paintSlider('survLimitSlider', 'survLimitValue', 'survLimitMin', 'survLimitMax',
            c.surveillanceLimitMb, this._maxFor(c.surveillanceStorageType), loaded);
        this.renderBudget('surveillance');
    },

    renderRecordings() {
        const c = this.config;
        const loaded = this._loaded.settings;
        this._paintTypeGroup('recStorageTypeBtns', c.recordingsStorageType, loaded,
            'btnRecSdCard', 'btnRecUsb', null);

        const banner = this._el('recStorageFallbackBanner');
        if (banner) {
            const configured = this.saved.recordingsStorageType;
            const active = this.recInfo.activeType || configured;
            const fellBack = loaded && (configured === 'SD_CARD' || configured === 'USB') && active === 'INTERNAL';
            banner.style.display = fellBack ? 'flex' : 'none';
            // While on the internal fallback the limit is clamped to what internal holds.
            const textEl = this._el('recStorageFallbackText');
            if (textEl && fellBack) {
                const eff = this.recInfo.effectiveLimitMb || 0;
                const cfgMb = this.saved.recordingsLimitMb || 0;
                textEl.textContent = (eff > 0 && cfgMb > 0 && eff < cfgMb)
                    ? this._tr('recording.storage_fallback_enforcing', { mb: eff })
                    : this._tr('recording.storage_fallback_internal');
            }
        }

        const pathEl = this._el('recStoragePath');
        if (pathEl && this.recInfo.path) {
            pathEl.textContent = this._tr('recording.saved_to',
                { path: this.recInfo.path.replace('/storage/emulated/0/', '') });
        }

        this._paintSlider('recLimitSlider', 'recLimitValue', 'recLimitMin', 'recLimitMax',
            c.recordingsLimitMb, this._maxFor(c.recordingsStorageType), loaded);
        this.renderBudget('recordings');
    },

    renderTrips() {
        const c = this.config;
        const loaded = this._loaded.trips;
        this._paintTypeGroup('tripStorageTypeBtns', c.tripsStorageType, loaded,
            'storageSdCard', 'storageUsb', null);

        const pathEl = this._el('tripStoragePath');
        const u = this.tripUsage;
        if (pathEl && u) {
            if (u.path) {
                pathEl.textContent = u.path;
            } else {
                const type = this.saved.tripsStorageType;
                pathEl.textContent = type === 'SD_CARD' ? this._tr('trip.sd_path_default')
                    : (type === 'USB' ? this._tr('trip.usb_path_default') : this._tr('trip.internal_path_default'));
            }
        }

        this._paintSlider('storageLimitSlider', 'storageLimitValue', 'tripLimitMin', 'tripLimitMax',
            c.tripsLimitMb, this._tripMaxFor(c.tripsStorageType), loaded);
        this.renderTripUsage();
        this.renderBudget('trips');
    },

    renderUsage() {
        const s = this.stats;
        if (!s) return;
        const pct = (bytes, mb) => Math.min(100, Math.round(bytes * 100 / (mb * 1024 * 1024)));
        const survMb = this.config.surveillanceLimitMb;
        const recMb = this.config.recordingsLimitMb;
        let survUsed = this._tr('surveillance.size_used', { size: s.sentryFormatted });
        let recUsed = this._tr('recording.storage_used', { size: this.formatSize(s.recBytes) });
        // Index still building: show progress instead of a stale 0 MB.
        if (s.warming) {
            const done = s.warming.done || 0;
            const total = s.warming.total || 0;
            const p = total > 0 ? Math.round(done * 100 / total) : 0;
            const fb = 'Indexing — ' + done + ' / ' + total + ' (' + p + '%)';
            survUsed = this._tr('surveillance.storage_indexing', { done: done, total: total, pct: p }, fb);
            recUsed = this._tr('recording.storage_indexing', { done: done, total: total, pct: p }, fb);
        }
        this._setText('survStorageUsed', survUsed);
        this._setText('survStorageLimit', survMb === 0 ? this._tr('storage.no_limit', null, 'No Limit') : this._tr('surveillance.size_limit_mb', { mb: survMb }));
        this._setFill('survStorageFill', survMb > 0 ? pct(s.sentryBytes, survMb) : 0);
        this._setText('storageUsed', recUsed);
        this._setText('storageLimit', recMb === 0 ? this._tr('storage.no_limit', null, 'No Limit') : this._tr('recording.storage_limit_mb', { mb: recMb }));
        this._setFill('storageFill', recMb > 0 ? pct(s.recBytes, recMb) : 0);
    },

    renderTripUsage() {
        const u = this.tripUsage;
        if (!u) return;
        const limitMb = this.config.tripsLimitMb;
        const fill = this._el('storageUsageFill');
        if (fill) {
            const pct = limitMb > 0 ? (u.unit === 'KB' ? ((u.usedMb / 1024) / limitMb * 100) : (u.usedMb / limitMb * 100)) : 0;
            fill.style.width = Math.min(100, Math.max(pct, u.count > 0 ? 0.5 : 0)) + '%';
        }
        let used;
        const lim = ' / ' + this._tr('storage.unit_mb', { n: limitMb }, limitMb + ' MB');
        if (limitMb === 0) used = this.formatSize(u.unit === 'KB' ? u.usedMb * 1024 : u.usedMb * 1024 * 1024) + ' / ' + this._tr('storage.no_limit', null, 'No Limit');
        else if (u.unit === 'KB') used = this._sizeUnit('KB', u.usedMb) + lim;
        else if (u.usedMb === 0 && u.count > 0) used = '< ' + this._tr('storage.unit_mb', { n: 1 }, '1 MB') + lim;
        else used = this._sizeUnit('MB', u.usedMb) + lim;
        this._setText('storageUsedText', used);
        if (BYD.i18n && BYD.i18n.plural) this._setText('storageTripsCount', BYD.i18n.plural('trip.stored', u.count));
    },

    /**
     * Combined-limit advisory against the live (unsaved) slider value. Only a
     * genuine unsaved pick counts as a volume move (see trips.js updateBudgetBanner).
     */
    renderBudget(section) {
        if (!BYD.storageBudget) return;
        const c = this.config;
        const keys = this._fields[section];
        const type = c[keys[0]] !== this.saved[keys[0]] ? c[keys[0]] : null;
        const target = {
            surveillance: ['survBudgetBanner', 'surveillance'],
            recordings: ['recBudgetBanner', 'recordings'],
            trips: ['tripBudgetBanner', 'trips']
        }[section];
        BYD.storageBudget.render(target[0], this.budget, target[1], c[keys[1]], type);
    },

    // ==================== New interface (#1944): one state line, two choices, one switch ====================
    // Shows `saved` (what the car confirmed), never the staged edits of the advanced cards.

    /** Where the new videos go, and whether the parked USB power keeps Sentry off the card. */
    _simplePlaces() {
        const s = this.saved;
        const rec = s.recordingsStorageType, surv = s.surveillanceStorageType;
        const recNow = this.recInfo.activeType || rec, survNow = this.survInfo.activeType || surv;
        const blocked = this.keepUsbPowerOnAccOff === false;
        return {
            rec: rec, surv: surv, recNow: recNow, survNow: survNow, blocked: blocked,
            // Sentry can only save in the car then, whatever is set: the recordings' place is the choice.
            choice: rec === surv || (blocked && rec !== 'INTERNAL') ? rec : '',
            recLost: rec !== 'INTERNAL' && recNow === 'INTERNAL',
            survLost: surv !== 'INTERNAL' && survNow === 'INTERNAL'
        };
    },

    _simpleVolume(type) {
        const v = this.volumes;
        if (type === 'SD_CARD') return { there: v.sdCardAvailable, free: v.sdCardFreeSpace, total: v.sdCardTotalSpace };
        if (type === 'USB') return { there: v.usbAvailable, free: v.usbFreeSpace, total: v.usbTotalSpace };
        return { there: true, free: v.internalFreeSpace, total: v.internalTotalSpace };
    },

    /** "storage.simple_<key>_car|sd|usb": whole sentences, so each language can decline the place. */
    _simplePlaceText(key, type, vars) {
        return this._tr('storage.simple_' + key + '_' + (type === 'SD_CARD' ? 'sd' : (type === 'USB' ? 'usb' : 'car')), vars);
    },

    /** Nothing can be saved there: the place is full and so is the car, where videos would go instead. */
    _simpleFull(type) {
        const MB = 1024 * 1024, car = this._simpleVolume('INTERNAL'), at = this._simpleVolume(type);
        return car.total > 0 && car.free < 512 * MB && (type === 'INTERNAL' || (at.total > 0 && at.free < 200 * MB));
    },

    /** { title, text, fault, button: [label, action], strip }: the first that applies. */
    _simpleState() {
        const t = (key, vars) => this._tr('storage.simple_' + key, vars);
        if (this._sdFormatPolling) return { title: t('formatting'), text: '' };
        if (!this._loaded.settings) {
            return this._settingsFailed
                ? { title: t('unreachable'), text: this._settingsError || '', fault: true, strip: t('nothing_changed'),
                    button: [this._tr('common.retry'), () => this._simpleRetry()] }
                : { title: t('checking'), text: '' };
        }
        const p = this._simplePlaces();
        // "videos", "drive recordings" or "Sentry videos", whichever is concerned.
        const who = (rec, surv) => (rec && surv ? 'all' : (rec ? 'rec' : 'surv'));
        const recFull = this._simpleFull(p.recNow), survFull = this._simpleFull(p.survNow);
        const lost = p.recLost ? p.rec : (p.survLost && !p.blocked ? p.surv : null);
        if (lost) {
            const both = who(p.recLost, p.survLost);
            return {
                title: both === 'all' && p.rec !== p.surv ? t('missing_both') : this._simplePlaceText(this._simpleVolume(lost).there ? 'cannot_save' : 'missing', lost), fault: true,
                text: this._simpleFull('INTERNAL') ? t('not_saved_' + both) : t('in_car_' + both)
            };
        }
        if (recFull || survFull) {
            return { title: this._simplePlaceText('full', recFull ? p.recNow : p.survNow), text: t('not_saved_' + who(recFull, survFull)), fault: true };
        }
        if (!this._usbPowerKnown && p.surv !== 'INTERNAL') return { title: t('checking'), text: '' };
        if (p.blocked && p.rec !== 'INTERNAL' && this._sentryParks) {
            const name = this._tr(this._wakeOnly ? 'surveillance.keep_usb_wake_name' : 'surveillance.keep_usb_power');
            return {
                title: t('parked'), text: this._simplePlaceText('drives', p.rec), strip: t('setting_off', { name: name }),
                button: [t('open_sentry'), () => {
                    if (this._anyDirty()) this._toast(t('apply_first'), 'warning');
                    else window.location.href = 'surveillance.html';
                }]
            };
        }
        // Without that power, a parked Sentry saves in the car whatever is chosen.
        const sentry = p.blocked && this._sentryParks ? 'INTERNAL' : (p.blocked && p.choice ? p.rec : p.surv);
        if (p.rec !== sentry) {
            return { title: t('two_places'), text: t('two_places_text', { sentry: this._simplePlaceText('name', sentry), recordings: this._simplePlaceText('name', p.rec) }) };
        }
        const at = this._simpleVolume(p.rec);
        return {
            title: this._simplePlaceText('new', p.rec), ok: true,
            text: at.total > 0 ? this._tr('recording.size_free', { size: this.formatSize(at.free) }) : ''
        };
    },

    /** Bytes the videos can take in the car: what is free, and what they hold there already. */
    _carRoom() {
        const mine = (this.stats && this.stats.byVolume && this.stats.byVolume.INTERNAL) || {};
        return Object.keys(mine).reduce((sum, key) => sum + mine[key], this.volumes.internalFreeSpace);
    },

    /**
     * Sizes that follow the card in the slot: a quarter, half, or Full (No Limit: the oldest go when it is nearly
     * full). The car's own storage also holds the apps: smaller shares, only what fits, and no Full to pick.
     */
    _simpleSizes(type) {
        const at = this._simpleVolume(type), car = type === 'INTERNAL', s = this.saved;
        const room = car ? this._carRoom() : Infinity;
        const sizes = [];
        (car ? [8, 4] : [4, 2]).forEach(share => {
            const gb = Math.round(at.total / share / 1000000000);
            // Half for Sentry, half for the drive recordings (two limits on the server).
            // The server counts a limit in MiB.
            if (gb >= 1 && gb * 1000 * 1048576 <= room && sizes.indexOf(gb * 500) < 0) sizes.push(gb * 500);
        });
        if (!sizes.length) return [];
        if (!car || (s.recordingsLimitMb === 0 && s.surveillanceLimitMb === 0)) sizes.push(0);
        return sizes;
    },

    renderSimple() {
        if (!this._el('stSimple')) return;
        const state = this._simpleState(), show = (id, on) => { this._el(id).hidden = !on; };
        this._setText('stSimpleTitle', state.title);
        this._setText('stSimpleText', state.text);
        this._el('stSimpleDash').classList.toggle('is-on', !!(state.ok || state.fault || state.strip));
        this._el('stSimpleDash').classList.toggle('is-fault', !!state.fault);
        show('stSimpleFix', !!state.strip);
        this._setText('stSimpleFixText', state.strip || '');
        if (state.button) this._setText('stSimpleFixBtn', state.button[0]);
        this._simpleAction = state.button ? state.button[1] : null;

        const ready = this._loaded.settings && !this._sdFormatPolling;
        const locked = !ready || !this._hydrated || this._simpleBusy || this._applying;
        const p = this._simplePlaces(), v = this.volumes, s = this.saved;
        const uses = type => p.rec === type || p.surv === type;
        const sd = v.sdCardAvailable || uses('SD_CARD'), usb = v.usbAvailable || uses('USB');
        const radio = (id, on, off) => {
            const input = this._el(id);
            input.checked = on;
            input.disabled = !!(locked || off);
        };
        const place = ready && (sd || usb);
        show('stSimplePlace', place);
        if (place) {
            show('stSimpleSd', sd);
            show('stSimpleUsb', usb);
            radio('stSimplePlaceCar', p.choice === 'INTERNAL');
            // Without its power setting the page can't say what Sentry would do there.
            radio('stSimplePlaceSd', p.choice === 'SD_CARD', !v.sdCardAvailable || !this._usbPowerKnown);
            radio('stSimplePlaceUsb', p.choice === 'USB', !v.usbAvailable || !this._usbPowerKnown);
            this._setText('stSimplePlaceText', p.choice ? '' : this._tr('storage.simple_pick_one'));
        }

        // One size for both needs one place that works.
        const sizes = ready && p.rec === p.surv && !p.recLost && !p.survLost ? this._simpleSizes(p.rec) : [];
        show('stSimpleSize', sizes.length > 1);
        if (sizes.length > 1) {
            const same = s.recordingsLimitMb === s.surveillanceLimitMb;
            for (let i = 0; i < 3; i++) {
                show('stSimpleSizeOpt' + i, i < sizes.length);
                if (i >= sizes.length) continue;
                radio('stSimpleSize' + i, same && s.recordingsLimitMb === sizes[i]);
                this._setText('stSimpleSizeName' + i, sizes[i] ? this._fmtMb(sizes[i] * 2) : this._tr('storage.simple_full'));
            }
            const custom = !(same && sizes.indexOf(s.recordingsLimitMb) >= 0) && s.recordingsLimitMb > 0 && s.surveillanceLimitMb > 0;
            this._setText('stSimpleSizeText', (custom ? this._tr('storage.simple_size_now', { size: this._fmtMb(Math.min(s.recordingsLimitMb + s.surveillanceLimitMb, Math.floor(this._simpleVolume(p.rec).total / 1000000))) }) + ' ' : '')
                + this._tr('storage.simple_size_text'));
        }

        const cdr = this.cdrConfig, info = this.cdrInfo;
        const cam = ready && v.sdCardAvailable && this._cdrVisible() && !!info
            && (cdr.enabled || info.bytes > 0 || document.documentElement.getAttribute('data-od-ui') === 'advanced');
        show('stSimpleCam', cam);
        if (cam) {
            radio('stSimpleCamOn', cdr.enabled, !this._cdrReady || this._cdrTogglePending || this._cdrCleanupPending
                || this._cdrWritesPending > 0 || !!this._cdrSaveTimer);
            if (this._cdrTogglePending) this._el('stSimpleCamOn').checked = this._el('cdrCleanupEnabled').checked;
            this._setText('stSimpleCamText', cdr.protectedHours > 0
                ? this._tr('storage.simple_cam_text', { hours: cdr.protectedHours }) : this._tr('storage.simple_cam_text_all'));
        }
        show('stSimpleRows', place || sizes.length > 1 || cam);
        this._renderSimpleMap(state.ok || state.strip ? p : null);
        this._reportCustom();
    },

    /** What takes the space where the drive recordings go. Hidden until every part of it is known. */
    _renderSimpleMap(p) {
        const type = p && p.recNow, at = type && this._simpleVolume(type), stats = this.stats;
        const known = !!(this._loaded.settings && at && at.total > 0 && stats && stats.byVolume && !stats.warming
            && (type !== 'SD_CARD' || this.cdrInfo));
        this._el('stSimpleMap').hidden = !known;
        if (!known) return;
        const by = stats.byVolume[type] || {};
        const parts = {
            Sentry: by.sentry || 0,
            Rec: (by.normal || 0) + (by.oemDashcam || 0) + (by.replay || 0) + (by.proximity || 0),
            Cam: type === 'SD_CARD' ? this.cdrInfo.bytes : 0
        };
        parts.Other = Math.max(0, at.total - at.free - parts.Sentry - parts.Rec - parts.Cam);
        Object.keys(parts).forEach(name => {
            this._setFill('stMap' + name, Math.min(100, parts[name] * 100 / at.total));
            this._el('stMapKey' + name).hidden = !(parts[name] > 0);
            this._setText('stMapSize' + name, this.formatSize(parts[name]));
        });
    },

    /** "Custom settings active": what Simple has no control for and differs from a fresh install. */
    _reportCustom() {
        const shell = window.OverdriveAppShell;
        if (!shell || !shell.setCustomized || !this._loaded.settings || !this._loaded.trips) return;
        const s = this.saved, cdr = this.cdrConfig, cam = this._cdrVisible() && this._cdrReady;
        const restart = this._el('sdRestartEnabled');
        shell.setCustomized('storage', [
            [s.tripsStorageType !== 'INTERNAL', 'tripStorageTypeBtns'],
            [s.tripsLimitMb !== 500, 'storageLimitSlider'],
            [cam && cdr.protectedHours !== 24, 'cdrProtectedSlider'],
            [cam && cdr.minFilesKeep !== 10, 'cdrMinKeepSlider'],
            // One size for both can't show these.
            [s.recordingsStorageType !== s.surveillanceStorageType && s.recordingsLimitMb !== 500, 'recLimitSlider'],
            [s.recordingsStorageType !== s.surveillanceStorageType && s.surveillanceLimitMb !== 500, 'survLimitSlider'],
            [restart && restart.checked && !this._sdRestartPending, 'sdRestartEnabled']
        ].filter(c => c[0]).map(c => this._el(c[1]).closest('.setting-row')));
    },

    _simpleRetry() {
        this._settingsFailed = false;
        this._settingsError = '';
        this.renderSimple();
        this.loadTripStorage();
        this.loadKeepUsbPower();
        this.loadStorageStats();
        return this.loadStorageSettings();
    },

    /**
     * One change at a time, decided on what the car holds now: fresh read, then `plan` returns the body to send
     * (null = nothing, or cancelled), then a new read paints what was really saved.
     */
    async _simpleWrite(plan) {
        if (this._simpleBusy || this._applying || this._sdFormatPolling || !this._hydrated || !this._loaded.settings) { this.renderSimple(); return; }
        if (this._isDirty('surveillance') || this._isDirty('recordings')) {
            this._toast(this._tr('storage.simple_apply_first'), 'warning');
            this.renderSimple();
            return;
        }
        this._simpleBusy = true;
        this.markChanged();
        this.renderSimple();
        try {
            if (!await this.loadStorageSettings()) throw new Error(this._tr('storage.simple_not_checked'));
            const facts = this._simpleFacts();
            const body = await plan();
            if (!body) return;
            // The question may have stood for a while: the answer counts only for what it was about.
            if (!await this.loadStorageSettings()) throw new Error(this._tr('storage.simple_not_checked'));
            if (this._simpleFacts() !== facts) throw new Error(this._tr('storage.simple_pick_again'));
            await this._enqueueWrite(async () => {
                this._applying = true;
                this._applyVersion++;
                try {
                    // The reply is what the car kept: right even if the read below fails.
                    this._adoptSaved(await this._postStorageSection('recordings', '/api/settings/storage', body, 'Storage save failed: '));
                } finally {
                    this._applying = false;
                }
            });
            this._toast(this._tr('recording.settings_applied'), 'success');
        } catch (e) {
            this._toast((e && e.message) || this._tr('errors.generic'), 'error');
        } finally {
            await this.loadStorageSettings();
            this._simpleBusy = false;
            this.markChanged();
            this.renderSimple();
            if (this._cdrVisible()) this.loadCdrConfig();
            setTimeout(() => this.loadStorageStats(), 1000);
        }
    },

    /** What a question is about: the places and limits, and the storage in the slot. */
    _simpleFacts() {
        const s = this.saved;
        return JSON.stringify([s.recordingsStorageType, s.surveillanceStorageType, s.recordingsLimitMb, s.surveillanceLimitMb]
            .concat(...['INTERNAL', 'SD_CARD', 'USB'].map(type => {
                const at = this._simpleVolume(type);
                return [at.there, at.total, this._maxFor(type)];
            })));
    },

    _adoptSaved(data) {
        ['surveillance', 'recordings'].forEach(section => {
            const typeKey = this._fields[section][0], limitKey = this._fields[section][1];
            if (data[typeKey]) this.config[typeKey] = data[typeKey];
            if (typeof data[limitKey] === 'number') this.config[limitKey] = data[limitKey];
            this._commit(section);
            const active = data[typeKey + 'Active'];
            if (active) (section === 'surveillance' ? this.survInfo : this.recInfo).activeType = active;
        });
    },

    _simpleAsk(title, parts, confirmLabel, danger) {
        return Promise.resolve(BYD.utils.confirmDialog({
            title: title, body: parts.join(' '), confirmLabel: confirmLabel, cancelLabel: this._tr('common.cancel'), danger: danger
        })).catch(() => false);
    },

    simplePlace(type) {
        return this._simpleWrite(async () => {
            const t = (key, vars) => this._tr('storage.simple_' + key, vars);
            if (type !== 'INTERNAL') {
                if (!await this.loadKeepUsbPower()) throw new Error(t('not_checked'));
                // Its size decides the limits: a card that doesn't give one can't be judged.
                if (!this._simpleVolume(type).there || !(this._simpleVolume(type).total > 0)) throw new Error(this._tr(type === 'SD_CARD' ? 'recording.sd_card_unavailable' : 'recording.usb_unavailable'));
            }
            const p = this._simplePlaces(), s = this.saved;
            const recMoves = p.rec !== type, survMoves = p.surv !== type && !(p.blocked && type !== 'INTERNAL');
            if (!recMoves && !survMoves) return null;
            const limits = (recMoves ? [s.recordingsLimitMb] : []).concat(survMoves ? [s.surveillanceLimitMb] : []);
            // The server lowers a limit the new place can't hold, for good, and the oldest go everywhere.
            const max = this._maxFor(type), less = limits.some(mb => mb > max);
            const parts = [t(less ? 'ask_less_room' : (type === 'SD_CARD' ? 'ask_to_sd' : 'ask_stay'))];
            // Each limit is checked against the whole car: together they can still fill it.
            if (type === 'INTERNAL' && (!s.recordingsLimitMb || !s.surveillanceLimitMb
                    || (s.recordingsLimitMb + s.surveillanceLimitMb) * 1048576 > this._carRoom())) parts.push(t('ask_fills_car'));
            if (!survMoves && p.surv !== type && this._sentryParks) parts.push(t('ask_sentry_stays'));
            let cam = false;
            if (type === 'SD_CARD') {
                const data = await this._sdFormatReadJson('/api/storage/external').catch(() => ({}));
                if (!data.ok || !data.data || !data.data.success) throw new Error(t('not_checked'));
                cam = !!data.data.sdTurnsCleanupOn;
                if (cam) {
                    parts.push(t('ask_cam'));
                    if (data.data.protectedHours > 0) parts.push(t('cam_ask_kept', { hours: data.data.protectedHours }));
                }
            }
            if (!await this._simpleAsk(this._simplePlaceText('ask', type), parts, this._simplePlaceText('use', type), less || cam)) return null;
            // One request: a lower limit goes with the place, so the car asks for its confirmation once, before anything changes.
            const body = {}, move = (typeKey, limitKey) => {
                body[typeKey] = type;
                if (s[limitKey] > max) body[limitKey] = max;
            };
            if (recMoves) move('recordingsStorageType', 'recordingsLimitMb');
            if (survMoves) move('surveillanceStorageType', 'surveillanceLimitMb');
            return body;
        });
    },

    simpleSize(index) {
        const mb = this._simpleSizes(this.saved.recordingsStorageType)[index];
        return this._simpleWrite(async () => {
            const p = this._simplePlaces(), s = this.saved;
            // Another card, or another place, since the tap: the sizes on screen are not the ones it holds.
            if (p.rec !== p.surv || mb === undefined || this._simpleSizes(p.rec)[index] !== mb) throw new Error(this._tr('storage.simple_pick_again'));
            const cap = value => (value === 0 ? Infinity : value);
            if (mb === s.recordingsLimitMb && mb === s.surveillanceLimitMb) return null;
            if (cap(mb) < cap(s.recordingsLimitMb) || cap(mb) < cap(s.surveillanceLimitMb)) {
                const ok = await this._simpleAsk(this._tr('storage.simple_less_title'),
                    [this._tr('storage.simple_less_text', { size: this._fmtMb(mb) })], this._tr('storage.simple_less_ok'), true);
                if (!ok) return null;
            }
            return { recordingsLimitMb: mb, surveillanceLimitMb: mb };
        });
    },

    /** The classic switch does the saving; turning it on deletes files, so this one asks first. */
    async simpleCam(on) {
        const toggle = this._el('cdrCleanupEnabled'), cdr = this.cdrConfig;
        if (this._simpleBusy) { this.renderSimple(); return; }
        if (on) {
            this._simpleBusy = true;
            this.markChanged();
            this.renderSimple();
            try {
                // What gets deleted depends on these: never from an old read.
                if (!await this.loadCdrConfig()) {
                    this._toast(this._tr('storage.simple_not_checked'), 'error');
                    return;
                }
                const parts = [this._tr('storage.simple_cam_ask', { size: this._fmtMb(cdr.reservedSpaceMb) })];
                if (cdr.protectedHours > 0) parts.push(this._tr('storage.simple_cam_ask_kept', { hours: cdr.protectedHours }));
                if (!await this._simpleAsk(this._tr('storage.simple_cam_title'), parts, this._tr('storage.simple_cam_ok'), true)) return;
            } finally {
                this._simpleBusy = false;
                this.markChanged();
                this.renderSimple();
            }
        }
        if (cdr.enabled === on) { this.renderSimple(); return; }
        toggle.checked = on;
        await this.toggleCdrCleanup();
        this.updateCdrUI();
    },

    // ==================== Edits (staged until Apply) ====================

    setSurvStorageType(type) {
        this._setStorageType('surveillance', type);
    },

    setRecStorageType(type) {
        this._setStorageType('recordings', type);
    },

    setTripStorageType(type) {
        this._setStorageType('trips', type);
    },

    _setStorageType(section, type) {
        const trips = section === 'trips';
        if (!this._editable(trips ? 'trips' : 'settings')) return;
        if (type === 'SD_CARD' && !this.volumes.sdCardAvailable) {
            this._toast(this._tr('recording.sd_card_unavailable'), 'error');
            return;
        }
        if (type === 'USB' && !this.volumes.usbAvailable) {
            this._toast(this._tr('recording.usb_unavailable'), 'error');
            return;
        }
        // Only surveillance must be able to write to the selected volume while parked.
        if (section === 'surveillance' && (type === 'SD_CARD' || type === 'USB')
                && this.keepUsbPowerOnAccOff === false) {
            this._toast(this._usbOffTitle(), 'warning');
            return;
        }
        const [typeKey, limitKey] = this._fields[section];
        this.config[typeKey] = type;
        const max = trips ? this._tripMaxFor(type) : this._maxFor(type);
        if (this.config[limitKey] > max) this.config[limitKey] = max;
        this._renderSection(section);
        if (!trips) this.renderUsage();
        this.updateCdrVisibility();
        this.markChanged();
    },

    _renderSection(section) {
        if (section === 'surveillance') this.renderSurveillance();
        else if (section === 'recordings') this.renderRecordings();
        else this.renderTrips();
    },

    setNoLimit(section, enabled) {
        if ((section === 'surveillance' || section === 'recordings') && !this._editable('settings')) return;
        if (section === 'trips' && !this._editable('trips')) return;
        const [typeKey, key] = this._fields[section];
        const previous = this.config[key];
        const ceiling = section === 'trips' ? this._tripMaxFor(this.config[typeKey])
            : this._maxFor(this.config[typeKey]);
        // Turning No Limit off must never shrink the cap below what was kept: back to the
        // last finite value, else the volume maximum (a low default would reap on Apply).
        this._lastFiniteMb = this._lastFiniteMb || {};
        if (enabled && previous > 0) this._lastFiniteMb[section] = previous;
        const restore = this._lastFiniteMb[section] || ceiling;
        this.config[key] = enabled ? 0 : Math.max(100, Math.min(restore, ceiling));
        this._renderSection(section);
        if (previous !== this.config[key]) {
            this.renderUsage();
            this.markChanged();
        }
    },

    updateSurvLimit(value) {
        this._updateLimit('surveillance', 'survLimitValue', value);
    },

    updateRecLimit(value) {
        this._updateLimit('recordings', 'recLimitValue', value);
    },

    updateTripLimit(value) {
        this._updateLimit('trips', 'storageLimitValue', value);
    },

    _updateLimit(section, valueId, value) {
        const trips = section === 'trips';
        if (!this._editable(trips ? 'trips' : 'settings')) return;
        const v = parseInt(value, 10);
        if (isNaN(v)) return;
        this.config[this._fields[section][1]] = v;
        this._setText(valueId, this._fmtMb(v));
        this.renderBudget(section);
        if (trips) this.renderTripUsage();
        else this.renderUsage();
        this.markChanged();
    },

    // ==================== Apply ====================

    async applySettings() {
        if (this._simpleOn() && this._lowersLimit()) {
            const ok = await this._simpleAsk(this._tr('storage.simple_less_title'),
                [this._tr('storage.simple_less_apply')], this._tr('storage.simple_less_ok'), true);
            if (!ok) {
                // The card with the edit may be hidden by now, and then nothing else could undo it.
                if (document.documentElement.getAttribute('data-od-ui') === 'simple') {
                    ['surveillance', 'recordings', 'trips'].forEach(section => this._revert(section));
                    this.renderAll();
                }
                return;
            }
        }
        return this._enqueueWrite(() => this._applyNow());
    },

    /** A staged limit is lower than what the car has (0 = No Limit). */
    _lowersLimit() {
        const cap = mb => (mb === 0 ? Infinity : mb);
        return ['surveillance', 'recordings', 'trips'].some(section => {
            const key = this._fields[section][1];
            return this._isDirty(section) && cap(this.config[key]) < cap(this.saved[key]);
        });
    },

    async _applyNow() {
        const sections = ['surveillance', 'recordings', 'trips'].filter(s => this._isDirty(s));
        const btn = this._el('btnApply');
        if (!sections.length || this._applying || this._simpleBusy) {
            this.markChanged();
            return;
        }
        const origHtml = btn ? btn.innerHTML : '';
        this._applying = true;
        this._applyVersion++;
        if (btn) {
            btn.disabled = true;
            btn.textContent = this._tr('common.saving', null, 'Saving…');
        }
        const errors = [];
        let rejected = null;
        let deleting = null;
        try {
            // One request per category, each with its own revert, so a rejected
            // volume on one never strands another half-applied.
            for (let i = 0; i < sections.length; i++) {
                const section = sections[i];
                try {
                    if (section === 'trips') {
                        rejected = await this._commitTrips();
                    } else {
                        const data = await this._commitSettingsSection(section);
                        const cleanup = data && data.cleanup;
                        if (cleanup && section === 'surveillance' && cleanup.surveillanceToDelete) {
                            deleting = this._tr('surveillance.settings_applied_deleting',
                                { files: cleanup.surveillanceFilesEstimate, size: cleanup.surveillanceToDelete });
                        } else if (cleanup && section === 'recordings' && cleanup.recordingsToDelete) {
                            deleting = this._tr('recording.settings_applied_deleting',
                                { files: cleanup.recordingsFilesEstimate, size: cleanup.recordingsToDelete });
                        }
                    }
                } catch (e) {
                    console.error('[Storage] apply ' + section + ' failed:', e);
                    errors.push({ section: section, error: e });
                }
            }
        } finally {
            this._applying = false;
        }

        this.renderAll();
        // Cleanup may run after a limit change; refresh what the server now holds.
        setTimeout(() => this.loadStorageStats(), 1000);
        if (sections.indexOf('surveillance') !== -1 || sections.indexOf('recordings') !== -1) this.loadStorageSettings();
        if (sections.indexOf('trips') !== -1) this.loadTripStorage();

        if (errors.length) {
            const first = errors[0];
            const msg = first.section === 'surveillance'
                ? this._tr('surveillance.save_failed',
                    { error: (first.error && first.error.message) || this._tr('errors.generic') })
                : this._tr('recording.save_settings_failed');
            this._toast(msg, 'error');
            if (btn) btn.innerHTML = origHtml;
        } else if (rejected) {
            const labels = { storageType: 'trip.settings.storage_location', storageLimitMb: 'trip.settings.storage_limit' };
            const fields = rejected.map(r => labels[r.field] ? this._tr(labels[r.field], null, r.field) : r.field).join(', ');
            this._toast(this._tr('trip.values_rejected', { fields: fields }, 'Some values rejected: ' + fields), 'warning');
            if (btn) btn.innerHTML = origHtml;
        } else {
            this._toast(deleting || this._tr('recording.settings_applied'), 'success');
            if (btn) {
                btn.textContent = this._tr('surveillance.saved_check');
                setTimeout(() => {
                    btn.innerHTML = origHtml;
                    this.markChanged();
                }, 1500);
            }
        }
        this.markChanged();
    },

    /** POST one category's changed fields to /api/settings/storage (partial writer). */
    async _commitSettingsSection(section) {
        const keys = this._fields[section];
        const typeKey = keys[0];
        const limitKey = keys[1];
        const body = {};
        if (this.config[typeKey] !== this.saved[typeKey]) body[typeKey] = this.config[typeKey];
        if (this.config[limitKey] !== this.saved[limitKey]) body[limitKey] = this.config[limitKey];

        // USB power may have been turned off on another page since the pick.
        if (section === 'surveillance' && body.surveillanceStorageType && body.surveillanceStorageType !== 'INTERNAL') {
            await this.loadKeepUsbPower();
            if (this.keepUsbPowerOnAccOff === false) {
                this._revert(section);
                throw new Error(this._usbOffTitle());
            }
        }

        const data = await this._postStorageSection(section, '/api/settings/storage', body, 'Storage save failed: ');
        // Baseline off the committed (possibly clamped) values.
        if (typeof data[limitKey] === 'number') this.config[limitKey] = data[limitKey];
        if (data[typeKey]) this.config[typeKey] = data[typeKey];
        this._commit(section);
        const info = section === 'surveillance' ? this.survInfo : this.recInfo;
        if (data[typeKey + 'Active']) info.activeType = data[typeKey + 'Active'];
        const path = data[section === 'surveillance' ? 'surveillancePath' : 'recordingsPath'];
        if (path) info.path = path;
        return data;
    },

    /** POST the changed trip fields; returns the server's per-field rejections, if any. */
    async _commitTrips() {
        const body = {};
        if (this.config.tripsStorageType !== this.saved.tripsStorageType) body.storageType = this.config.tripsStorageType;
        if (this.config.tripsLimitMb !== this.saved.tripsLimitMb) body.storageLimitMb = this.config.tripsLimitMb;
        const data = await this._postStorageSection('trips', '/api/trips/storage', body, 'Trip storage save failed: ');
        // An unavailable volume keeps the old type and a limit may be clamped:
        // adopt what the server kept.
        if (data.appliedType) this.config.tripsStorageType = data.appliedType;
        if (typeof data.appliedLimitMb === 'number') this.config.tripsLimitMb = data.appliedLimitMb;
        this._commit('trips');
        return (data.rejected && data.rejected.length) ? data.rejected : null;
    },

    /** Already inside the Apply queue; don't enqueue a second write here. */
    async _postStorageSection(section, url, body, errorPrefix) {
        let resp;
        try {
            resp = await fetch(url, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(body)
            });
        } catch (e) {
            // No reply: the WebView's error text is English, show catalog text instead.
            console.warn('[Storage] ' + url + ' got no reply:', e);
            throw new Error(this._tr('offline.car_unreachable', null,
                "Can't reach the car. The command may not have been delivered."));
        }
        let data = null;
        try { data = await resp.json(); } catch (e) { data = null; }
        // A rejected storage type commits nothing: restore the baseline.
        if (!resp.ok || !data || data.success !== true) {
            this._revert(section);
            if (!(data && data.error)) console.warn('[Storage] ' + errorPrefix + resp.status);
            throw new Error((data && data.error) || this._tr('errors.generic', null, 'Something went wrong'));
        }
        return data;
    },

    // ==================== Factory dashcam (DVR) clean-up ====================

    /** SD-only: shown while any category is (or is being set) on the SD card. */
    _cdrWanted() {
        const c = this.config;
        const sd = this.volumes.sdCardAvailable;
        return (this._loaded.settings && sd
                && (c.surveillanceStorageType === 'SD_CARD' || c.recordingsStorageType === 'SD_CARD'))
            || (this._loaded.trips && c.tripsStorageType === 'SD_CARD');
    },

    _cdrVisible() {
        const card = this._el('cdrCleanupCard');
        return !!card && card.style.display !== 'none';
    },

    updateCdrVisibility() {
        const card = this._el('cdrCleanupCard');
        if (!card) return false;
        const wasVisible = card.style.display !== 'none';
        const show = this._cdrWanted();
        card.style.display = show ? 'block' : 'none';
        if (show && !wasVisible) {
            this._cdrReady = false;
            this.updateCdrUI();
            if (this._hydrated) return this.loadCdrConfig();
        }
        return false;
    },

    loadCdrConfig(fromTick) {
        if (fromTick && this._cdrLoading) return this._cdrLoading;
        const p = this._loadCdrConfigNow();
        this._cdrLoading = p;
        p.then(() => { if (this._cdrLoading === p) this._cdrLoading = null; });
        return p;
    },

    async _loadCdrConfigNow() {
        if (this._cdrWritesPending > 0) return false;
        const writeVersion = this._cdrWriteVersion;
        try {
            const resp = await fetch('/api/storage/external');
            const data = await resp.json();
            if (data.success
                    && this._cdrWritesPending === 0
                    && writeVersion === this._cdrWriteVersion) {
                this._cdrReady = true;
                this.cdrConfig.enabled = !!data.cleanupEnabled;
                this._adoptCdrLimits(data);
                this.cdrInfo = {
                    cdrPath: data.cdrPath,
                    cdrUsage: data.cdrUsageFormatted,
                    bytes: data.cdrUsage || 0,
                    cdrFileCount: data.cdrFileCount,
                    cdrProtected: data.cdrProtectedFormatted,
                    cdrDeletable: data.cdrDeletableFormatted,
                    totalFreed: data.totalBytesFreedFormatted,
                    totalDeleted: data.totalFilesDeleted,
                    monitoringActive: !!data.monitoringActive,
                    lastCleanupTime: data.lastCleanupTime || 0,
                    recommendAutoCleanup: !!data.recommendAutoCleanup
                };
                this.updateCdrUI();
                return true;
            }
        } catch (e) {
            console.warn('Failed to load CDR config:', e);
        }
        return false;
    },

    _adoptCdrLimits(data) {
        if (typeof data.reservedSpaceMb === 'number') this.cdrConfig.reservedSpaceMb = data.reservedSpaceMb;
        if (typeof data.protectedHours === 'number') this.cdrConfig.protectedHours = data.protectedHours;
        if (typeof data.minFilesKeep === 'number') this.cdrConfig.minFilesKeep = data.minFilesKeep;
    },

    updateCdrUI() {
        const busy = Object.keys(this._cdrDirty).length > 0;
        const toggle = this._el('cdrCleanupEnabled');
        if (toggle) {
            if (!this._cdrTogglePending) toggle.checked = this.cdrConfig.enabled;
            toggle.disabled = !this._cdrReady
                || this._cdrTogglePending || this._cdrCleanupPending
                || this._cdrWritesPending > 0 || !!this._cdrSaveTimer || busy;
        }
        const cleanupButton = this._el('cdrCleanupNow');
        if (cleanupButton) {
            cleanupButton.disabled = !this._cdrReady || !this.cdrConfig.enabled
                || this._cdrCleanupPending || this._cdrWritesPending > 0
                || !!this._cdrSaveTimer || busy;
        }

        const badge = this._el('cdrCleanupBadge');
        if (badge) {
            badge.textContent = this.cdrConfig.enabled ? this._tr('status.on') : this._tr('status.off');
            badge.className = 'status-badge ' + (this.cdrConfig.enabled ? 'active' : 'inactive');
        }

        const slidersLocked = !this._cdrReady || this._cdrCleanupPending
            || this._cdrTogglePending || this._cdrWritesPending > 0;
        this._paintCdrSlider('reservedSpaceMb', 'cdrReserved', slidersLocked);
        this._paintCdrSlider('protectedHours', 'cdrProtected', slidersLocked);
        this._paintCdrSlider('minFilesKeep', 'cdrMinKeep', slidersLocked);

        this.renderSimple();
        const info = this.cdrInfo;
        if (!info) return;
        this._setText('cdrPath', info.cdrPath || this._tr('recording.not_found'));
        this._setText('cdrUsage', info.cdrUsage || '--');
        this._setText('cdrFileCount', info.cdrFileCount == null ? '--' : info.cdrFileCount);
        this._setText('cdrProtected', info.cdrProtected || '--');
        this._setText('cdrDeletable', info.cdrDeletable || '--');

        const monEl = this._el('cdrMonitoring');
        if (monEl) {
            if (!this.cdrConfig.enabled) {
                monEl.textContent = this._tr('common.disabled');
                monEl.style.color = '';
            } else if (info.monitoringActive) {
                monEl.textContent = this._tr('common.running');
                monEl.style.color = 'var(--status-success)';
            } else {
                monEl.textContent = this._tr('common.idle');
                monEl.style.color = 'var(--on-surface-variant)';
            }
        }

        this._setText('cdrLastCleanup', this._formatRelativeTime(info.lastCleanupTime));

        const banner = this._el('cdrRecommendBanner');
        if (banner) banner.style.display = info.recommendAutoCleanup ? 'block' : 'none';

        this._setText('cdrTotalFreed', info.totalFreed || '0 B');
        this._setText('cdrTotalDeleted', info.totalDeleted == null ? '--' : info.totalDeleted);
    },

    _cdrValueText(key, value) {
        if (key === 'reservedSpaceMb') return this._fmtMb(value);
        if (key === 'protectedHours') return this._tr('recording.unit_hours', { n: value });
        return value;
    },

    _paintCdrSlider(key, prefix, locked) {
        const value = this.cdrConfig[key];
        const slider = this._el(prefix + 'Slider');
        if (slider) {
            slider.value = value;
            slider.disabled = locked;
        }
        this._setText(prefix + 'Value', this._cdrValueText(key, value));
    },

    _formatRelativeTime(ts) {
        if (!ts || ts <= 0) return this._tr('recording.never');
        const diffSec = Math.floor((Date.now() - ts) / 1000);
        if (diffSec < 0) return this._tr('recording.just_now');
        if (diffSec < 60) return this._tr('recording.seconds_ago', { n: diffSec });
        if (diffSec < 3600) return this._tr('recording.minutes_ago', { n: Math.floor(diffSec / 60) });
        if (diffSec < 86400) return this._tr('recording.hours_ago', { n: Math.floor(diffSec / 3600) });
        return this._tr('recording.days_ago', { n: Math.floor(diffSec / 86400) });
    },

    async toggleSdRestart() {
        const toggle = this._el('sdRestartEnabled');
        if (!toggle || this._sdRestartPending) return;
        const on = toggle.checked;
        this._sdRestartPending = toggle.disabled = true;
        try {
            const data = await this._postJson('/api/settings/storage', { sdStuckRestart: on });
            toggle.checked = data ? !!data.sdStuckRestart : !on;
            if (!data) this._toast(this._tr('storage.sd_restart_failed'), 'error');
        } finally {
            this._sdRestartPending = toggle.disabled = false;
        }
        this.loadStorageSettings();  // a read from before the change must not paint over it
    },

    async toggleCdrCleanup() {
        const toggle = this._el('cdrCleanupEnabled');
        if (!toggle || !this._hydrated || !this._cdrReady
                || this._cdrTogglePending || this._cdrCleanupPending
                || this._cdrWritesPending > 0 || this._cdrSaveTimer
                || Object.keys(this._cdrDirty).length > 0) return;
        const enabled = toggle.checked;
        const previous = this.cdrConfig.enabled;
        let saved = false, failure = null;
        this._cdrTogglePending = true;
        this._cdrWriteVersion++;
        this._cdrWritesPending++;
        this.updateCdrUI();
        try {
            const data = await this._postJson('/api/storage/external/config', { enabled: enabled }, e => { failure = e; });
            if (!data) {
                this.cdrConfig.enabled = previous;
                // No reply says nothing about what the car did.
                this._toast(failure && failure.fromCar ? failure.message
                    : (failure instanceof TypeError ? this._tr('offline.car_unreachable') : this._tr('recording.cdr_toggle_failed')), 'error');
                return;
            }
            saved = true;
            this.cdrConfig.enabled = data.cleanupEnabled == null ? enabled : !!data.cleanupEnabled;
            this._adoptCdrLimits(data);
            this.updateCdrUI();
            this._toast(this.cdrConfig.enabled
                ? this._tr('recording.cdr_enabled')
                : this._tr('recording.cdr_disabled'), 'success');
        } finally {
            this._cdrWritesPending--;
            this._cdrTogglePending = false;
            if (!saved) this._cdrReady = false;
            this.updateCdrUI();
            if (!this._cdrReady && this._cdrWritesPending === 0 && !this._cdrSaveTimer) {
                this.loadCdrConfig();
            }
        }
    },

    _cdrSlidersLocked() {
        return !this._hydrated || !this._cdrReady || this._cdrCleanupPending
            || this._cdrTogglePending || this._cdrWritesPending > 0;
    },

    updateCdrReserved(value) {
        this._updateCdrLimit('reservedSpaceMb', 'cdrReservedValue', value);
    },

    updateCdrProtected(value) {
        this._updateCdrLimit('protectedHours', 'cdrProtectedValue', value);
    },

    updateCdrMinKeep(value) {
        this._updateCdrLimit('minFilesKeep', 'cdrMinKeepValue', value);
    },

    _updateCdrLimit(key, valueId, value) {
        if (this._cdrSlidersLocked()) return;
        const v = parseInt(value, 10);
        this.cdrConfig[key] = v;
        this._cdrDirty[key] = v;
        this._cdrWriteVersion++;
        this._setText(valueId, this._cdrValueText(key, v));
        this.saveCdrConfig();
    },

    /** DVR sliders save on their own (debounced), as on the source pages. */
    saveCdrConfig() {
        if (this._cdrSaveTimer) clearTimeout(this._cdrSaveTimer);
        this._cdrSaveTimer = setTimeout(() => {
            this._cdrSaveTimer = null;
            this._flushCdrConfig();
        }, 200);
        this.updateCdrUI();
    },

    async _flushCdrConfig() {
        if (!this._hydrated || !this._cdrReady) return;
        const body = this._cdrDirty;
        this._cdrDirty = {};
        if (Object.keys(body).length === 0) return;
        const writeVersion = this._cdrWriteVersion;
        this._cdrWritesPending++;
        this.updateCdrUI();
        let saved = false;
        try {
            const data = await this._postJson('/api/storage/external/config', body);
            if (!data) return;
            saved = true;
            if (writeVersion !== this._cdrWriteVersion) return;
            if (data.cleanupEnabled != null) {
                this.cdrConfig.enabled = !!data.cleanupEnabled;
            }
            this._adoptCdrLimits(data);
            this.updateCdrUI();
        } finally {
            this._cdrWritesPending--;
            if (!saved) this._cdrReady = false;
            this.updateCdrUI();
            if (!this._cdrReady && this._cdrWritesPending === 0 && !this._cdrSaveTimer) {
                this.loadCdrConfig();
            }
        }
    },

    _cdrCleanupBlocked() {
        const button = this._el('cdrCleanupNow');
        return !this._hydrated || !this._cdrReady || !this.cdrConfig.enabled
            || this._cdrCleanupPending || this._cdrWritesPending > 0
            || !!this._cdrSaveTimer || Object.keys(this._cdrDirty).length > 0
            || !!(button && button.disabled);
    },

    /** Deletes factory dashcam files, so it asks first (as the Trips page did). */
    _confirmCdrCleanup() {
        const body = this._tr('trip.cdr.delete_confirm', null, 'Delete old BYD dashcam files to free space?');
        if (BYD.utils && BYD.utils.confirmDialog) {
            return Promise.resolve(BYD.utils.confirmDialog({
                title: this._tr('recording.cdr_title'),
                body: body,
                confirmLabel: this._tr('recording.cdr_cleanup_now_v2'),
                cancelLabel: this._tr('common.cancel'),
                danger: true
            })).catch(() => false);
        }
        return Promise.resolve(window.confirm(body));
    },

    async triggerCdrCleanup() {
        if (this._cdrCleanupBlocked()) return;
        if (!await this._confirmCdrCleanup()) return;
        if (this._cdrCleanupBlocked()) return;
        this._cdrCleanupPending = true;
        this.updateCdrUI();
        try {
            this._toast(this._tr('recording.cdr_cleaning'), 'info');
            const resp = await fetch('/api/storage/external/cleanup', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({})
            });
            const data = await resp.json();
            if (data.success) {
                const msg = data.filesDeleted > 0
                    ? this._tr('recording.cdr_freed', { size: data.freedFormatted, files: data.filesDeleted })
                    : this._tr('recording.cdr_no_cleanup');
                this._toast(msg, 'success');
                this.loadCdrConfig();
            } else {
                this._toast(data.error || this._tr('recording.cdr_cleanup_failed'), 'error');
            }
        } catch (e) {
            this._toast(this._tr('recording.cdr_trigger_failed'), 'error');
        } finally {
            this._cdrCleanupPending = false;
            this.updateCdrUI();
        }
    },

    // ==================== SD card formatting ====================

    retrySdFormatEligibility() {
        // A transient busy/error does not change the card key. A manual retry
        // must bypass the once-per-card poll gate but never bypass POST checks.
        if (this._sdFormatPolling || this._sdFormatChecking) return;
        this._checkSdFormatEligibility();
    },

    /** Show an actionable format control only after a read-only identity check.
     * In particular, DiLink 100 and USB-bridged slots with no proven identity
     * get a translated reason without a clickable format operation.
     */
    async _checkSdFormatEligibility() {
        if (this._sdFormatChecking || this._sdFormatPolling) return;
        this._sdFormatChecking = true;
        this._sdFormatEligible = false;
        this._sdFormatRetryable = false;
        const seq = ++this._sdFormatEligibilitySeq;
        const button = this._el('sdFormatButton');
        const stopDvr = this._el('sdFormatStopDvr');
        const retry = this._el('sdFormatRetryButton');
        if (button) button.disabled = true;
        if (stopDvr) stopDvr.disabled = true;
        if (retry) { retry.style.display = 'none'; retry.disabled = true; }
        this._setText('sdFormatEligibility', this._tr('storage.sd_format_checking'));
        try {
            const reply = await this._sdFormatReadJson('/api/storage/external/format/target', { cache: 'no-store' });
            if (seq !== this._sdFormatEligibilitySeq) return;
            const target = reply.data;
            this._sdFormatEligible = !!(this.volumes.sdCardAvailable && reply.ok
                && target && target.success === true && target.identityVerifiable === true
                && target.uuid && target.identityToken && target.capacityBytes > 0);
            this._sdFormatRetryable = !this._sdFormatEligible && (!target
                || target.reasonCode === 'storage_busy' || !target.reasonCode
                || target.reasonCode === 'generic' || target.reasonCode === 'changed');
            this._setText('sdFormatEligibility', this._sdFormatEligible ? ''
                : (target ? this._sdFormatReason(target) : this._tr('storage.sd_format_preview_failed')));
        } catch (ignored) {
            if (seq === this._sdFormatEligibilitySeq) {
                this._sdFormatRetryable = true;
                this._setText('sdFormatEligibility', this._tr('storage.sd_format_preview_failed'));
            }
        } finally {
            // An older request must not re-enable controls for a replacement card.
            if (seq !== this._sdFormatEligibilitySeq) return;
            this._sdFormatChecking = false;
            const locked = !this._sdFormatEligible || this._sdFormatPolling;
            if (button) button.disabled = locked;
            if (stopDvr) stopDvr.disabled = locked;
            if (retry) {
                retry.style.display = this._sdFormatRetryable && !this._sdFormatPolling ? '' : 'none';
                retry.disabled = !this._sdFormatRetryable || this._sdFormatPolling;
            }
        }
    },

    /** Daemon messages are diagnostic; display a translated reason, not English raw text. */
    _sdFormatReason(data) {
        // A cancelled or unavailable Face ID / fingerprint check: auth.js already localized it.
        if (data && /^step_up_/.test(data.code) && data.error) return data.error;
        const code = data && data.reasonCode ? data.reasonCode : 'generic';
        return this._tr('storage.sd_format_reason_' + code, null,
            this._tr('storage.sd_format_failed'));
    },

    async _sdFormatReadJson(url, options) {
        const resp = await fetch(url, options || { cache: 'no-store' });
        // A native bridge/proxy can return non-JSON on transient unavailability.
        let data = null;
        try { data = await resp.json(); } catch (ignored) { /* retry by caller */ }
        return { ok: resp.ok, status: resp.status, data: data };
    },

    async _pollSdFormat(jobId) {
        if (this._sdFormatPolling) return;
        this._sdFormatPolling = true;
        this.renderSimple();
        this._sdFormatRetryable = false;
        const retry = this._el('sdFormatRetryButton');
        if (retry) { retry.style.display = 'none'; retry.disabled = true; }
        const button = this._el('sdFormatButton');
        const status = this._el('sdFormatStatus');
        const t = k => this._tr('storage.' + k);
        if (button) button.disabled = true;
        let failures = 0;
        try {
            // Do not impose a browser-side deadline on a still-running vold job.
            // A 900s sm command + 300s mount poll can exceed the old 140s window.
            while (true) {
                await new Promise(resolve => { this._sdFormatPollTimer = setTimeout(resolve, 2000); });
                this._sdFormatPollTimer = null;
                let result;
                try {
                    result = await this._sdFormatReadJson('/api/storage/external/format/status', { cache: 'no-store' });
                } catch (ignored) { result = null; }
                const job = result && result.data;
                if (!result || !result.ok || !job || !job.success || job.jobId !== jobId) {
                    failures++;
                    // A daemon restart loses its in-memory job ID. Do not claim
                    // success/failure of the old job based on a different job.
                    if (result && result.ok && job && job.success === true
                            && job.jobId !== jobId) {
                        if (status) status.textContent = t('sd_format_reason_unverified');
                        return;
                    }
                    if (status && failures >= 3) status.textContent = t('sd_format_poll_retry');
                    continue;
                }
                failures = 0;
                if (job.state === 'running' || job.state === 'recovering') {
                    if (status) status.textContent = t('sd_format_progress');
                    continue;
                }
                const ok = job.state === 'succeeded';
                const message = ok ? t('sd_format_success') : this._sdFormatReason(job);
                if (status) status.textContent = message;
                this._toast(message, ok ? 'success' : 'error');
                if (ok) {
                    this.loadCdrConfig();
                    this.loadStorageStats();
                    this.loadStorageSettings();
                }
                return;
            }
        } finally {
            this._sdFormatPolling = false;
            // A format can change the card UUID and eligibility. Fail closed
            // until a new preview proves it is still the internal slot's card.
            this._sdFormatEligible = false;
            this._sdFormatCheckedKey = null;
            if (button) button.disabled = true;
            this.renderVolumes();
            this.renderSimple();
        }
    },

    async _resumeSdFormat() {
        if (this._sdFormatPolling) return;
        try {
            const response = await this._sdFormatReadJson('/api/storage/external/format/status', { cache: 'no-store' });
            const job = response.data;
            if (response.ok && job && job.success && job.state === 'running' && job.jobId) {
                this._pollSdFormat(job.jobId);
            } else if (response.ok && job && job.state === 'recovering') {
                this._setText('sdFormatStatus', this._tr('storage.sd_format_reason_recovery'));
            }
        } catch (ignored) { /* No action on an unavailable daemon; do not infer failure. */ }
    },

    async formatSdCard() {
        const button = this._el('sdFormatButton');
        const status = this._el('sdFormatStatus');
        if (!button || button.disabled || !this._sdFormatEligible
                || this._sdFormatPolling || !this.volumes.sdCardAvailable) return;
        button.disabled = true;
        const t = (key, vars) => this._tr('storage.' + key, vars);
        const report = (message) => {
            if (status) status.textContent = message;
            this._toast(message, 'error');
        };
        try {
            const preview = await this._sdFormatReadJson('/api/storage/external/format/target', { cache: 'no-store' });
            const target = preview.data;
            if (!preview.ok || !target || !target.success || !target.uuid || !target.label
                    || !target.identityToken
                    || !(target.capacityBytes > 0) || !(target.usedBytes >= 0)) {
                report(target ? this._sdFormatReason(target) : t('sd_format_preview_failed'));
                return;
            }
            if (!target.identityVerifiable) {
                report(t('sd_format_reason_media_identity'));
                return;
            }
            const card = target.label + ' (' + this.formatSize(target.capacityBytes) + ' '
                + t('sd_format_capacity') + ', ' + this.formatSize(target.usedBytes) + ' '
                + t('sd_format_used') + ')';
            const warning = t('sd_format_confirm_body', { card: card });
            const stopFactoryDvr = !!(this._el('sdFormatStopDvr') && this._el('sdFormatStopDvr').checked);
            const fullWarning = warning + (stopFactoryDvr ? '\n' + t('sd_format_dvr_restore_warning') : '');
            const confirmed = BYD.utils && BYD.utils.confirmDialog
                ? await Promise.resolve(BYD.utils.confirmDialog({
                    title: t('sd_format_confirm_title'), body: fullWarning,
                    confirmLabel: t('sd_format_confirm'),
                    cancelLabel: this._tr('common.cancel'), danger: true
                })).catch(() => false)
                : window.confirm(fullWarning);
            if (!confirmed) return;
            if (status) status.textContent = t('sd_format_progress');
            const response = await this._sdFormatReadJson('/api/storage/external/format', {
                method: 'POST', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ confirmed: true, expectedUuid: target.uuid,
                    expectedIdentityToken: target.identityToken, stopFactoryDvr: stopFactoryDvr })
            });
            const submitted = response.data;
            if (response.status !== 202 || !submitted || !submitted.success || !submitted.jobId) {
                report(submitted ? this._sdFormatReason(submitted) : t('sd_format_request_unavailable'));
                return;
            }
            await this._pollSdFormat(submitted.jobId);
        } catch (e) {
            report(t('sd_format_request_unavailable'));
        } finally {
            if (!this._sdFormatPolling) button.disabled = !this._sdFormatEligible;
        }
    },

    // ==================== Recover missing trips ====================

    /**
     * Rebuild trip rows from telemetry still on disk. The scan runs server-side
     * in the background, so start it and poll /api/trips/recover/status.
     */
    async recoverTrips() {
        if (this._recoverRunning) return;
        const btn = this._el('tripRecoverBtn');
        const out = this._el('tripRecoverResult');
        const t = (k, fb) => this._tr(k, null, fb);
        this._recoverRunning = true;
        if (btn) {
            btn.disabled = true;
            btn.textContent = t('trip.recover.scanning', 'Scanning…');
        }
        if (out) out.style.display = 'none';

        const finish = (data) => {
            const msg = (data && data.message) || (data && data.success
                ? t('trip.recover.done', 'Recovery complete.')
                : t('trip.recover.failed', 'Recovery failed.'));
            if (out) {
                out.textContent = msg;
                out.style.display = 'block';
            }
            this._toast(msg, (data && data.success) ? (data.recovered > 0 ? 'success' : 'info') : 'error');
            // Recovered telemetry counts against the trip limit.
            if (data && data.success && data.recovered > 0) this.loadTripStorage();
            this._recoverRunning = false;
            if (btn) {
                btn.disabled = false;
                btn.textContent = t('trip.recover.button', 'Scan & Recover Trips');
            }
        };

        const poll = async (attempt) => {
            // Up to ~10 min (200 × 3s) for a large FUSE-bridged SD.
            if (attempt > 200) {
                finish({ success: false, message: t('trip.recover.timeout', 'Recovery is taking too long. Check the Trips tab shortly.') });
                return;
            }
            try {
                const r = await fetch('/api/trips/recover/status');
                const s = await r.json();
                if (s && s.done) {
                    finish(s);
                    return;
                }
                setTimeout(() => poll(attempt + 1), 3000);
            } catch (e) {
                setTimeout(() => poll(attempt + 1), 3000);
            }
        };

        try {
            const resp = await fetch('/api/trips/recover', { method: 'POST' });
            const data = await resp.json();
            if (!resp.ok || (data && data.error)) {
                finish({ success: false, message: (data && (data.message || data.error)) || t('trip.recover.failed', 'Recovery failed.') });
                return;
            }
            // started:false + running = another run is going; poll that one.
            poll(0);
        } catch (e) {
            console.warn('[Storage] recover start failed:', e);
            finish({ success: false, message: t('trip.recover.failed', 'Recovery failed.') });
        }
    }
};

window.StoragePage = BYD.storagePage;
