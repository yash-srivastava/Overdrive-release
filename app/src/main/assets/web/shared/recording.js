/** Recording settings and status; storage controls live on storage.html. */

window.BYD = window.BYD || {};

BYD.recording = {
    config: {
        // Single recording quality tier — ECONOMY/STANDARD/HIGH/PREMIUM/MAX.
        // Replaces the legacy parallel recordingBitrate + recordingQuality
        // strings. Server resets to STANDARD on first load post-migration.
        recordingQuality: 'STANDARD',
        // streamingQuality is owned by the camera controller dropdown in
        // index.html — recording settings page no longer renders it.
        recordingCodec: 'H264',
        cameraFps: 15,
        // Server-supplied for UI dynamic rendering (filled by loadConfig):
        cameraFpsActual: null,
        cameraFpsClampNote: null,
        cameraFpsRequested: null,
        recordingQualityOptions: {},
        activeRecordingEstimate: null,
        nativeResolution: null,
        recordingMode: 'NONE',
        proximityGuard: {
            triggerLevel: 'RED',
            preRecordSeconds: 5,
            postRecordSeconds: 10,
            blindSpotTrigger: false
        },
        // OEM dashcam recording mode mirror — 'off' | 'continuous' | 'smart'.
        // Hydrated by loadOemDashcam() and committed via the oem-tab branch
        // in saveSettings() so the picker waits for Apply, not the click.
        oemRecordingMode: 'off',
        // OEM DVR frame rate: 'follow' (the recording fps) | 'fixed' at oemFps;
        // oemProximityIdle = opt-in low-rate pre-roll while Proximity Guard waits.
        oemFpsMode: 'fixed',
        oemFps: 30,
        oemProximityIdle: false,
        // Lens-dewarp strength (Fitzgibbon division model). 0..100, 0=off.
        // Shared with surveillance page via UnifiedConfigManager
        // recording.rectifyStrength. Default 0 here so the dirty-diff
        // baseline is a real number even before loadConfig() fires.
        rectifyStrength: 0,
        // Car-on recording width (0 = native): recording.outputWidth, saved on Apply like the
        // other Quality settings.
        outputWidth: 0,
        // camera.recordingEngine as 'gpu' / 'cpu' ('' until loaded). Saved on Apply through
        // /api/surveillance/config, which restarts the camera service when it changes.
        recordingEngine: '',
        // Clip segment length in minutes (2/5/10). Shared with the
        // surveillance page via recording.segmentDurationMinutes — one control
        // governs both ACC-on dashcam and ACC-off surveillance rotation.
        segmentDurationMinutes: 2
    },
    savedConfig: null,
    hasUnsavedChanges: false,
    lastConfigTimestamp: 0,  // Track config file timestamp for sync
    _hydrated: false,
    // The car's values arrived: quality (/api/settings/quality), unified (rectify, proximity guard) and a mode.
    // A tab whose sources haven't refuses edits and Apply, which would save the defaults on screen.
    _qualityLoaded: false,
    _unifiedLoaded: false,
    _modeLoaded: false,
    _writeQueue: Promise.resolve(),
    _layoutWritePending: false,
    _layoutWriteVersion: 0,
    _recordingLayout: 'standard',
    _dashcamUseWindshield: false,
    _windshieldAvailable: false,
    _telemetryWriteVersion: 0,
    _audioWritesPending: 0,
    _audioWriteVersion: 0,
    _geocodingWritesPending: 0,
    _geocodingWriteVersion: 0,
    _listAdvancedWrites: 0,
    _audioHoldWrites: 0,
    _modeWrites: 0,
    _modeWriteVersion: 0,

    _enqueueWrite(task) {
        const run = () => task();
        const next = this._writeQueue.then(run, run);
        this._writeQueue = next.catch(() => {});
        return next;
    },

    async _postJson(url, body) {
        return this._enqueueWrite(async () => {
            try {
                const resp = await fetch(url, {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify(body)
                });
                const data = await resp.json();
                if (!resp.ok || !data || data.success !== true) {
                    throw new Error(data && data.error ? data.error : 'Request rejected');
                }
                return data;
            } catch (e) {
                console.warn('Recording settings POST failed (' + url + '):', e);
                return null;
            }
        });
    },

    _postTelemetry(body) {
        this._telemetryWriteVersion++;
        return this._postJson('/api/settings/telemetry-overlay', body);
    },

    async init() {
        // Reconnect in place rather than reloading the page.
        if (!this._reconnectBound && window.BYD && BYD.offline && typeof BYD.offline.onReconnect === 'function') {
            this._reconnectBound = true;
            BYD.offline.onReconnect(() => this._refreshAfterReconnect());
        }
        await this.loadConfig();
        await Promise.all([
            this.loadTodayCount(),
            this.loadTelemetryOverlay(),
            this.loadAudioRecording(),
            this.loadGeocoding(),
            this.loadNativeDvr(),
            this.loadOemDashcam(),
            this.loadRecordingLayout(),
            this.loadRecordingEngine(),
        ]);
        this.savedConfig = JSON.parse(JSON.stringify(this.config));
        this.updateUI();
        this._hydrated = true;
        if (BYD.utils && BYD.utils.unlockSettingsHydration) {
            BYD.utils.unlockSettingsHydration();
        }
        // The hero line is composed from option labels; rebuild it once they are re-translated.
        if (BYD.i18n && BYD.i18n.onChange) BYD.i18n.onChange(() => { this.renderHeroSummary(); this.renderSimple(); });
        // The new interface is one page: Apply follows every group there, only the open tab's in classic.
        window.addEventListener('od:ui-mode', () => this.markChanged());

        // Status polling is handled by core.js - no need to duplicate
        
        // Reload config when page becomes visible (user switches back to tab)
        document.addEventListener('visibilitychange', () => {
            // reloadConfig protects unsaved edits.
            if (document.visibilityState === 'visible') {
                this.reloadConfig();
            }
        });
        
        // SOTA: More frequent config refresh (every 10s) to catch app UI changes quickly
        setInterval(() => {
            // Configuration and status are not visible in a hidden WebView.
            // The visibilitychange handler above refreshes on return.
            if (document.hidden) return;
            this.reloadConfig();
            if (this.hasUnsavedChanges) this.refreshCodecAvailability();
            // Skip 2 of every 3 ticks while the recordings index is down
            // (10s → 30s effective) so a permanently-down index doesn't get
            // polled 6×/min for as long as the page stays open.
            this._statsSkip = (this._statsSkip || 0) + 1;
            if (!this._indexDown || this._statsSkip % 3 === 0) {
                this.loadTodayCount();
            }
        }, 10000);

        // Re-evaluate Apply enabled-state when the bottom tab changes —
        // markChanged() reads the active tab id each call so the button
        // reflects only the visible tab's dirty state. Mirroring
        // surveillance.js: also re-hydrate the OEM card on tab activation
        // so the picker never lingers in its hard-coded {aria-busy="true"}
        // dim state if init's first loadOemDashcam was superseded
        // mid-flight (token race) or hit a transient daemon-not-ready.
        var self = this;
        document.addEventListener('ot-tabs:active-changed', function (ev) {
            self.markChanged();
            try {
                if (ev && ev.detail && ev.detail.id === 'oem') {
                    self.loadOemDashcam();
                    self.loadNativeDvr();
                }
            } catch (_) {}
        });
        // A reconnect while the reads above were on their way: read what didn't arrive (a banner that shows again gets its own).
        if (this._reconnectDuringInit) {
            this._reconnectDuringInit = false;
            if (!(BYD.offline && typeof BYD.offline.isActive === 'function' && BYD.offline.isActive())) this._refreshAfterReconnect();
        }
    },

    /** Reads only what never arrived (loaded settings follow the 10 s poll). While hidden: on the next return,
     *  once; while init reads: when it's done. A focused address field keeps its typing. */
    _refreshAfterReconnect() {
        if (document.hidden) {
            if (this._reconnectDeferred) return;
            this._reconnectDeferred = true;
            const shown = () => {
                if (document.hidden) return;
                document.removeEventListener('visibilitychange', shown);
                this._reconnectDeferred = false;
                this._refreshAfterReconnect();
            };
            document.addEventListener('visibilitychange', shown);
            return;
        }
        if (!this._hydrated) { this._reconnectDuringInit = true; return; }
        if (!this._tabLoaded('quality') || !this._tabLoaded('capture')) this.reloadConfig();
        if (!this._nativeDvrLoaded) this.loadNativeDvr();
        if (!this._geocodingLoaded
                && document.activeElement !== document.getElementById('geocodingCustomUrl')) this.loadGeocoding();
    },

    /** Whether a tab's fields hold the car's values (false: its edits and Apply are refused). */
    _tabLoaded(tab) {
        if (tab === 'quality') return this._qualityLoaded && this._unifiedLoaded;
        if (tab === 'capture') return this._unifiedLoaded && this._modeLoaded;
        return true;
    },

    /** At most once per 3 s: a slider drag refuses every input event. */
    _toastNotLoaded() {
        const now = Date.now();
        if (this._notLoadedToastAt != null && Math.abs(now - this._notLoadedToastAt) < 3000) return;
        this._notLoadedToastAt = now;
        const key = 'recording.settings_not_loaded';
        let text = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key) : null;
        if (!text || text === key) text = 'Could not read the saved recording settings — reload the page before changing them.';
        if (BYD.utils && BYD.utils.toast) BYD.utils.toast(text, 'error');
    },
    
    async _loadQualityConfig(reload) {
        try {
            const resp = await fetch('/api/settings/quality');
            const data = await resp.json();
            if (!data.success) return;
            this.renderCodecAvailability(data.codecAvailability, data.recordingCodecRuntime);
            const timestamp = data.lastModified || 0;
            // A refresh must not overwrite an edit made while the request was in flight.
            if (reload && (this.hasUnsavedChanges ||
                    (!(timestamp > this.lastConfigTimestamp) && this._qualityLoaded))) return;

            Object.assign(this.config, {
                recordingQuality: data.recordingQuality || 'STANDARD',
                recordingCodec: data.recordingCodec || 'H264',
                cameraFps: typeof data.cameraFps === 'number' ? data.cameraFps : 15,
                cameraFpsActual: data.cameraFpsActual || null,
                cameraFpsClampNote: data.cameraFpsClampNote || null,
                cameraFpsRequested: data.cameraFpsRequested || null,
                recordingQualityOptions: data.recordingQualityOptions || {},
                qualityOptionsByFps: data.qualityOptionsByFps || null,
                activeRecordingEstimate: data.activeRecordingEstimate || null,
                nativeResolution: data.nativeResolution || null
            });
            if (typeof data.segmentDurationMinutes === 'number') {
                this.config.segmentDurationMinutes = data.segmentDurationMinutes;
            }
            this.lastConfigTimestamp = reload ? timestamp : (data.lastModified || Date.now());
            this._qualityLoaded = true;
            if (reload) {
                this.savedConfig = JSON.parse(JSON.stringify(this.config));
                this.updateUI();
                console.log('Recording config reloaded (timestamp:', timestamp, ')');
            }
        } catch (e) {
            if (reload) console.warn('Failed to reload config:', e);
        }
    },

    _applyCameraCards(config, reload) {
        try {
            const mode = config.camera && config.camera.cameraMode;
            const card = document.getElementById('rectifyCard');
            if (card) card.style.display = (mode === 'dilink4' || mode === 'dilink5') ? 'none' : '';
            const vehicle = config.vehicle || {};
            const isTang = String(vehicle.modelId || '').trim().toLowerCase() === 'tang'
                && vehicle.modelSource !== 'unset';
            const dl5Card = document.getElementById('dl5FisheyeCard');
            if (dl5Card) dl5Card.style.display = (mode === 'dilink5' && isTang) ? '' : 'none';
            if (!reload) {
                const strength = config.recording && config.recording.dilink5FisheyeStrength;
                this.showDl5FisheyeStrength(typeof strength === 'number' ? strength : 0);
            }
        } catch (_) {}
    },

    _applyUnifiedRecording(config, reload) {
        const recording = config.recording;
        this._storageType = config.storage && config.storage.recordingsStorageType;
        // Recordings list advanced options (shared with the app): enabled once the saved value is known.
        const listToggle = document.getElementById('recordingsListAdvanced');
        if (listToggle && !this._listAdvancedWrites) {
            listToggle.checked = !!(config.recordings && config.recordings.listAdvanced === true);
            listToggle.disabled = false;
        }
        const holdToggle = document.getElementById('audioHoldInPark');
        if (holdToggle && !this._audioHoldWrites) {
            holdToggle.checked = !!(recording && recording.audioHoldInPark === true);
            holdToggle.disabled = false;
        }
        // Unified values are shared with surveillance and may change without a new quality timestamp.
        if (!reload || !this.hasUnsavedChanges) {
            if (recording && typeof recording.rectifyStrength === 'number') {
                const strength = recording.rectifyStrength < 0 ? 0 : Math.min(100, recording.rectifyStrength);
                this.config.rectifyStrength = strength;
                if (reload && this.savedConfig) this.savedConfig.rectifyStrength = strength;
            } else if (!reload) {
                this.config.rectifyStrength = 0;
            }
            if (recording) {
                const outputWidth = this.normalizeDrivingOutput(recording).outputWidth;
                this.config.outputWidth = outputWidth;
                if (reload && this.savedConfig) this.savedConfig.outputWidth = outputWidth;
                this.renderDrivingOutput(this.config);
            }
            if (reload && recording && typeof recording.segmentDurationMinutes === 'number') {
                let duration = recording.segmentDurationMinutes;
                if (duration !== 2 && duration !== 5 && duration !== 10) duration = 2;
                if (duration !== this.config.segmentDurationMinutes) {
                    this.config.segmentDurationMinutes = duration;
                    if (this.savedConfig) this.savedConfig.segmentDurationMinutes = duration;
                    document.querySelectorAll('#clipDurationBtns .btn-toggle').forEach(btn => {
                        btn.classList.toggle('active', btn.dataset.value === String(duration));
                    });
                }
            }
        }
        this._applyCameraCards(config, reload);
        if ((!reload || !this.hasUnsavedChanges) && config.proximityGuard) {
            const server = config.proximityGuard;
            const current = this.config.proximityGuard;
            this.config.proximityGuard = {
                triggerLevel: server.triggerLevel || current.triggerLevel || 'RED',
                preRecordSeconds: server.preRecordSeconds || current.preRecordSeconds || 5,
                postRecordSeconds: server.postRecordSeconds || current.postRecordSeconds || 10,
                blindSpotTrigger: server.blindSpotTrigger === true
            };
            if (reload && this.savedConfig) {
                this.savedConfig.proximityGuard = JSON.parse(JSON.stringify(this.config.proximityGuard));
            }
        }
    },

    async _loadRecordingConfig(reload) {
        const modeVersion = this._modeWriteVersion;
        await this._loadQualityConfig(reload);

        // Keep the reads serial: unified mode wins. During a refresh defer publication
        // until both reads finish so an in-flight edit cannot be overwritten.
        let mode = null;
        try {
            const response = await fetch('/api/recording/mode');
            const data = await response.json();
            if (data.status === 'ok') {
                mode = data.mode || 'NONE';
                if (!reload) {
                    this.config.recordingMode = mode;
                    this._modeLoaded = true;
                }
            }
        } catch (e) {}

        try {
            const response = await fetch('/api/settings/unified');
            const data = await response.json();
            if (data.success && data.config) {
                if (!reload) this._unifiedLoaded = true;
                const recording = data.config.recording;
                if (recording && !this._modeWrites && modeVersion === this._modeWriteVersion) this._lastMode = recording.lastMode;
                if (recording && recording.mode) {
                    mode = recording.mode;
                    if (!reload) {
                        this.config.recordingMode = mode;
                        this._modeLoaded = true;
                    }
                }
                this._applyUnifiedRecording(data.config, reload);
                if (reload && !this.hasUnsavedChanges) this._unifiedLoaded = true;
            }
        } catch (e) {
            if (!reload) console.warn('Failed to load unified config:', e);
        }
        if (reload && mode && !this.hasUnsavedChanges && modeVersion === this._modeWriteVersion) {
            this.config.recordingMode = mode;
            if (this.savedConfig) this.savedConfig.recordingMode = mode;
            this._modeLoaded = true;
        }
    },

    async reloadConfig() {
        if (this.hasUnsavedChanges || this._modeWrites) return;
        await this._loadRecordingConfig(true);
        await this.loadTelemetryOverlay();
        await this.loadAudioRecording();
        await this.loadOemDashcam();
        await this.loadRecordingLayout();

        // Recheck after the awaited reads before resetting the dirty baseline.
        if (this.hasUnsavedChanges || this._modeWrites) return;
        this.savedConfig = JSON.parse(JSON.stringify(this.config));
        this.updateUI();
    },

    async loadConfig() {
        await this._loadRecordingConfig(false);
    },

    // Only the Today counter remains on this page. Storage owns usage and quota UI.
    async loadTodayCount() {
        try {
            const resp = await fetch('/api/recordings/stats');
            const data = await resp.json();
            const today = document.getElementById('recToday');
            if (data.indexUnavailable) {
                this._indexDown = true;
                if (today) today.textContent = '--';
                this._todayCount = null;
                this.renderSimple();
                return;
            }
            this._indexDown = false;
            if (data.success) {
                // The Recordings list card matters only once the car has dashcam clips (absent while warming).
                const listCard = document.getElementById('recordingsListCard');
                if (listCard && typeof data.hasDashcamClips === 'boolean') listCard.style.display = data.hasDashcamClips ? '' : 'none';
                if (today) {
                    // Exclude sentry clips; old daemons expose the same counts as flat fields.
                    const types = data.byType;
                    const count = ['normal', 'proximity', 'replay'].reduce((sum, type) => {
                        const value = types ? (types[type] || {}).todayCount : data[type + 'TodayCount'];
                        return sum + (value || 0);
                    }, 0);
                    today.textContent = count + ' →';
                    this._todayCount = count;
                    this.renderSimple();
                }

                // Retain the single warming retry chain so the count catches up with the index.
                if (this._warmingPollTimer) {
                    clearTimeout(this._warmingPollTimer);
                    this._warmingPollTimer = null;
                }
                if (data.indexState && data.indexState.warming) {
                    const attempt = Math.min(this._warmingPollAttempt || 0, 8);
                    const delay = Math.min(2000 * Math.pow(2, attempt), 10000);
                    this._warmingPollAttempt = (this._warmingPollAttempt || 0) + 1;
                    this._warmingPollTimer = setTimeout(() => {
                        this._warmingPollTimer = null;
                        this.loadTodayCount();
                    }, delay);
                } else {
                    this._warmingPollAttempt = 0;
                }
            }
        } catch (e) {
            console.warn('Failed to load recording count:', e);
        }
    },

    /**
     * Lens-dewarp slider (0..100). Updates the displayed label and marks
     * the quality tab dirty — Apply persists via /api/settings/unified
     * which fires UnifiedConfigManager listeners; the active recorder picks
     * up the new value within one frame. The CPU engine starts a new segment
     * when correction turns on or off (its clips are corrected at playback).
     *
     * Also lightly debounced live-pushes to the daemon so users get
     * immediate visual confirmation without having to hit Apply for every
     * slider tweak. Apply is still required to persist across daemon
     * restart (the live POST already calls updateSection so this is
     * actually idempotent — keeping markChanged for the Apply UX).
     */
    updateRectifyStrength(value) {
        var v = parseInt(value);
        if (isNaN(v)) v = 0;
        if (v < 0) v = 0;
        if (v > 100) v = 100;
        this.config.rectifyStrength = v;
        var label = document.getElementById('rectifyValue');
        if (label) {
            // i18n.t can return the key itself if the catalog hasn't loaded
            // yet; fall back to a literal "Off" so the label never reads as
            // a raw key like "recording.rectify_off" or empty string.
            var offTxt = (BYD.i18n && typeof BYD.i18n.t === 'function')
                ? BYD.i18n.t('recording.rectify_off') : null;
            if (!offTxt || offTxt === 'recording.rectify_off') offTxt = 'Off';
            label.textContent = (v === 0) ? offTxt : (v + '%');
        }
        this.markChanged();
        // Put back (settings never arrived): nothing goes live either.
        if (this.config.rectifyStrength !== v) return;
        // Debounced live POST so the recorder applies the new value as the
        // user drags. Avoids hammering the daemon on every input event.
        if (this._rectifyDebounce) clearTimeout(this._rectifyDebounce);
        var self = this;
        this._rectifyDebounce = setTimeout(function () {
            self._postJson('/api/settings/unified', {
                section: 'recording',
                data: { rectifyStrength: v }
            });
        }, 200);
    },

    /** recording.outputWidth as the page keeps it (unknown width = native). */
    normalizeDrivingOutput(rec) {
        var w = parseInt(rec.outputWidth);
        if ([1920, 1600, 1280, 960].indexOf(w) < 0) w = 0;
        return { outputWidth: w };
    },

    /** Marks the button for the given outputWidth. */
    renderDrivingOutput(cfg) {
        var d = this.normalizeDrivingOutput(cfg || {});
        document.querySelectorAll('#outputWidthBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === String(d.outputWidth)));
    },

    /** Loads the recording engine setting and what the camera service uses now. */
    async loadRecordingEngine() {
        try {
            const resp = await fetch('/api/surveillance/config');
            const d = await resp.json();
            if (!d || d.success === false) return;
            const cfg = d.config ? d.config : d;
            if (typeof cfg.recordingEngineCpu !== 'boolean') return;
            if (!this.hasUnsavedChanges) {
                this.config.recordingEngine = cfg.recordingEngineCpu ? 'cpu' : 'gpu';
                if (this.savedConfig) this.savedConfig.recordingEngine = this.config.recordingEngine;
            }
            this._recordingEngineActive = cfg.recordingEngineActive || '';
            this._recordingEngineWhy = cfg.recordingEngineWhy || '';
            this.renderRecordingEngine();
        } catch (e) {
            console.warn('Recording engine not loaded:', e);
        }
    },

    /** Shows the chosen engine and the one in use (with the reason the GPU is used). */
    renderRecordingEngine() {
        const v = this.config.recordingEngine;
        document.querySelectorAll('#recordingEngineBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === v));
        const st = document.getElementById('recordingEngineStatus');
        if (!st) return;
        const active = String(this._recordingEngineActive || '').toUpperCase();
        if (!active) {
            st.textContent = '';
            return;
        }
        const why = this._recordingEngineWhy;
        st.textContent = BYD.i18n.t('recording.recording_engine_in_use', {engine: active})
            + (why && active === 'GPU' && v === 'cpu' ? ' (' + why + ')' : '');
    },

    /** 'gpu' / 'cpu'; Apply saves it and restarts the camera service. */
    setRecordingEngine(engine) {
        this.config.recordingEngine = engine === 'cpu' ? 'cpu' : 'gpu';
        this.renderRecordingEngine();
        this.markChanged();
    },

    /** Car-on recording width (0 = native); Apply saves it, it applies at the next drive. */
    setOutputWidth(width) {
        this.config.outputWidth = this.normalizeDrivingOutput({ outputWidth: width }).outputWidth;
        this.renderDrivingOutput(this.config);
        this.markChanged();
    },

    /** Renders the DiLink 5 fisheye slider + label for a 0..100 value. */
    showDl5FisheyeStrength(value) {
        var v = parseInt(value);
        if (isNaN(v) || v < 0) v = 0;
        if (v > 100) v = 100;
        var slider = document.getElementById('dl5FisheyeSlider');
        if (slider) slider.value = v;
        var label = document.getElementById('dl5FisheyeValue');
        if (label) {
            var offTxt = (BYD.i18n && typeof BYD.i18n.t === 'function')
                ? BYD.i18n.t('recording.rectify_off') : null;
            if (!offTxt || offTxt === 'recording.rectify_off') offTxt = 'Off';
            label.textContent = (v === 0) ? offTxt : (v + '%');
        }
        return v;
    },

    /**
     * DiLink 5 (Tang) fisheye un-warp: its own key, recording.dilink5FisheyeStrength,
     * saved live (debounced) through updateSection — no Apply needed, and it never
     * touches rectifyStrength.
     */
    updateDl5FisheyeStrength(value) {
        var v = this.showDl5FisheyeStrength(value);
        if (this._dl5FisheyeDebounce) clearTimeout(this._dl5FisheyeDebounce);
        var self = this;
        this._dl5FisheyeDebounce = setTimeout(function () {
            self._postJson('/api/settings/unified', {
                section: 'recording',
                data: { dilink5FisheyeStrength: v }
            });
        }, 200);
    },

    /**
     * Per-tab dirty diff. Recording page tabs:
     *   capture  — recordingMode, proximityGuard
     *   quality  — recordingQuality, recordingCodec, cameraFps
     *   oem      — oemRecordingMode
     *   status   — read-only
     * Storage is managed separately on storage.html.
     * (recordingBitrate field removed; tier-based recordingQuality replaces it.
     *  streamingQuality moved to the camera controller dropdown in index.html.)
     */
    _recTabFieldMap: {
        capture: ['recordingMode', 'proximityGuard'],
        quality: ['recordingQuality', 'recordingCodec', 'cameraFps', 'rectifyStrength', 'segmentDurationMinutes',
                  'outputWidth', 'recordingEngine'],
        oem:     ['oemRecordingMode', 'oemFpsMode', 'oemFps', 'oemProximityIdle']
    },

    _tabDirty: function () {
        if (!this.savedConfig) return {};
        var dirty = {};
        var map = this._recTabFieldMap;
        for (var tabId in map) {
            var fields = map[tabId];
            var d = false;
            for (var i = 0; i < fields.length; i++) {
                var k = fields[i];
                if (JSON.stringify(this.config[k]) !== JSON.stringify(this.savedConfig[k])) {
                    d = true; break;
                }
            }
            dirty[tabId] = d;
        }
        return dirty;
    },

    markChanged() {
        var dirtyByTab = this._tabDirty();
        // An edit on a tab whose settings never arrived is put back: Apply would save the defaults.
        var refused = false;
        for (var tab in dirtyByTab) {
            if (!dirtyByTab[tab] || this._tabLoaded(tab)) continue;
            this._recTabFieldMap[tab].forEach(function (k) {
                var v = this.savedConfig[k];
                this.config[k] = v === undefined ? v : JSON.parse(JSON.stringify(v));
            }, this);
            dirtyByTab[tab] = false;
            refused = true;
        }
        if (refused) {
            this.updateUI();
            this._toastNotLoaded();
        }
        this.hasUnsavedChanges = false;
        for (var k in dirtyByTab) {
            if (dirtyByTab[k]) { this.hasUnsavedChanges = true; break; }
        }
        this._dirtyByTab = dirtyByTab;

        var btn = document.getElementById('btnApply');
        if (btn) {
            var activeTab = this._activeTabId();
            var activeIsDirty = this._onePage() ? this.hasUnsavedChanges : !!dirtyByTab[activeTab];
            btn.disabled = !activeIsDirty;
            btn.classList.toggle('has-changes', activeIsDirty);
        }
        this.renderHeroSummary();
        this.renderSimple();
    },

    // Hero sub-line: the applied mode, tier, codec and clip length, using the option labels shown on the page.
    renderHeroSummary() {
        const sub = document.getElementById('recHeroSub');
        if (!sub || !this.savedConfig) return;
        const c = this.savedConfig;
        const label = (selector) => {
            try {
                const el = document.querySelector(selector);
                return el ? el.textContent.replace(/\s+/g, ' ').trim() : '';
            } catch (e) { return ''; }
        };
        const parts = c.recordingMode === 'NONE'
            ? [BYD.i18n.t('recording.select_mode_desc')]
            : [
                label('input[name="recordingMode"][value="' + c.recordingMode + '"] + .mode-card .mode-name'),
                label('#recQualityBtns .btn-toggle[data-value="' + c.recordingQuality + '"]'),
                label('#codecBtns .btn-toggle[data-value="' + c.recordingCodec + '"]'),
                label('#clipDurationBtns .btn-toggle[data-value="' + c.segmentDurationMinutes + '"]')
            ];
        sub.textContent = parts.filter(Boolean).join(' · ');
    },

    formatFps(value) {
        const unit = BYD.i18n && BYD.i18n.t
            ? BYD.i18n.t('recording.unit_fps', { n: value }) : null;
        return unit && unit !== 'recording.unit_fps' ? unit : String(value);
    },

    updateUI() {
        // Single recording quality tier (replaces parallel recordingQuality + recordingBitrate).
        document.querySelectorAll('#recQualityBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === this.config.recordingQuality));
        document.querySelectorAll('#codecBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === this.config.recordingCodec));
        const fpsSlider = document.getElementById('cameraFpsSlider');
        if (fpsSlider) fpsSlider.value = String(this.config.cameraFps);
        const fpsValue = document.getElementById('cameraFpsValue');
        if (fpsValue) fpsValue.textContent = this.formatFps(this.config.cameraFps);
        document.querySelectorAll('#clipDurationBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === String(this.config.segmentDurationMinutes)));

        // Tier metadata (Mbps, GB/hr, qualityEquivalent) comes from the
        // recordingQualityOptions block in /api/quality. UI re-renders the
        // per-tier subtitle whenever updateUI runs so the labels reflect
        // current codec + fps choices live.
        this.renderActiveEstimate();
        this.renderFpsActual();
        
        // Update recording mode radio buttons
        const modeRadio = document.querySelector(`input[name="recordingMode"][value="${this.config.recordingMode}"]`);
        if (modeRadio) modeRadio.checked = true;
        
        // Show/hide proximity settings
        this.updateProximitySettingsVisibility();
        
        // Update proximity guard settings
        const triggerLevel = document.getElementById('triggerLevel');
        if (triggerLevel) triggerLevel.value = this.config.proximityGuard.triggerLevel || 'RED';
        this.syncTriggerLevelBtns();
        const bsdTrigger = document.getElementById('bsdTriggerToggle');
        if (bsdTrigger) bsdTrigger.checked = this.config.proximityGuard.blindSpotTrigger === true;
        
        const preSlider = document.getElementById('preRecordSlider');
        const preValue = document.getElementById('preRecordValue');
        if (preSlider && preValue) {
            preSlider.value = this.config.proximityGuard.preRecordSeconds || 5;
            preValue.textContent = BYD.i18n.t('recording.unit_seconds', {n: preSlider.value});
            document.getElementById('timelinePre').textContent = BYD.i18n.t('recording.unit_seconds', {n: preSlider.value});
        }

        const postSlider = document.getElementById('postRecordSlider');
        const postValue = document.getElementById('postRecordValue');
        if (postSlider && postValue) {
            postSlider.value = this.config.proximityGuard.postRecordSeconds || 10;
            postValue.textContent = BYD.i18n.t('recording.unit_seconds', {n: postSlider.value});
            document.getElementById('timelinePost').textContent = BYD.i18n.t('recording.unit_seconds', {n: postSlider.value});
        }

        this.renderDrivingOutput(this.config);
        this.renderRecordingEngine();

        // Lens-dewarp slider (shared with surveillance flow).
        var rectifySlider = document.getElementById('rectifySlider');
        var rectifyLabel = document.getElementById('rectifyValue');
        if (rectifySlider) {
            var rs = (typeof this.config.rectifyStrength === 'number')
                ? this.config.rectifyStrength : 0;
            rectifySlider.value = rs;
            if (rectifyLabel) {
                var offTxt = (BYD.i18n && typeof BYD.i18n.t === 'function')
                    ? BYD.i18n.t('recording.rectify_off') : null;
                if (!offTxt || offTxt === 'recording.rectify_off') offTxt = 'Off';
                rectifyLabel.textContent = (rs === 0) ? offTxt : (rs + '%');
            }
        }

        // File size estimate is now rendered by renderActiveEstimate() (called
        // earlier in updateUI). The legacy updateFileSizeEstimate() that
        // computed sizes locally from a hardcoded bitrate map was removed —
        // size + qualityEquivalent now come from the server via the
        // recordingQualityOptions / activeRecordingEstimate API fields.

        // Reset Apply button state after UI update (no unsaved changes after load)
        this.hasUnsavedChanges = false;
        const btn = document.getElementById('btnApply');
        if (btn) {
            btn.disabled = true;
        }
        this.renderHeroSummary();
        this.renderSimple();
    },
    
    // ==================== New interface (#1944) ====================
    // One Dashcam switch and one question, saved at each tap; the rest waits behind "Show advanced options".

    /** Every group shows on one page there (app-tabs.js, data-ot-flat-simple="always"). */
    _onePage() {
        return !!document.documentElement.getAttribute('data-od-ui');
    },

    /** Back on: the mode used before it was switched off, else while driving. */
    setDashcam(on) {
        const last = this._lastMode;
        return this.setMode(!on ? 'NONE' : last === 'CONTINUOUS' || last === 'PROXIMITY_GUARD' ? last : 'DRIVE_MODE');
    },

    async setMode(mode) {
        if (!this._hydrated) return;
        if (!this._modeLoaded) {
            this.renderSimple();
            this._toastNotLoaded();
            return;
        }
        this._rememberMode(this.config.recordingMode);
        this.config.recordingMode = mode;
        this._modeWrites++;
        this._modeWriteVersion++;
        this._showMode();
        try {
            await this._enqueueWrite(() => this._postMode(mode));
            this.savedConfig.recordingMode = mode;
        } catch (e) {
            console.error('recording.setMode error:', e);
            // A newer tap keeps its own pick.
            if (this.config.recordingMode === mode) this.config.recordingMode = this.savedConfig.recordingMode;
            if (BYD.utils && BYD.utils.toast) BYD.utils.toast(BYD.i18n.t('recording.save_settings_failed'), 'error');
        } finally {
            this._modeWrites--;
            this._showMode();
            this.markChanged();
        }
    },

    /** The mode to come back to when the Dashcam is switched on again. */
    _rememberMode(mode) {
        if (mode && mode !== 'NONE') this._lastMode = mode;
    },

    _showMode() {
        const radio = document.querySelector('input[name="recordingMode"][value="' + this.config.recordingMode + '"]');
        if (radio) radio.checked = true;
        this.updateProximitySettingsVisibility();
        this.renderSimple();
    },

    /** Sets the mode on the car and in the shared settings, with the mode to come back to when it is switched off. */
    async _postMode(mode) {
        const post = async (url, body) => {
            const resp = await fetch(url, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(body)
            });
            const data = await resp.json();
            if (!resp.ok || !data || (data.success !== true && data.status !== 'ok')) {
                throw new Error((data && (data.error || data.message)) || (url + ' ' + resp.status));
            }
        };
        const data = { mode: mode };
        if (mode === 'NONE' && this._lastMode) data.lastMode = this._lastMode;
        await post('/api/recording/mode', { mode: mode });
        await post('/api/settings/unified', { section: 'recording', data: data });
    },

    renderSimple() {
        const dash = document.getElementById('recDash');
        if (!dash) return;
        const mode = this.config.recordingMode;
        const on = mode !== 'NONE';
        // What the car reports counts only for the mode shown: after a tap it is one poll behind.
        const live = this._live && this._live.mode === mode ? this._live.cls : '';
        dash.classList.toggle('is-on', on);
        dash.classList.toggle('is-fault', live === 'errored');
        document.getElementById('recDashOn').checked = on;
        document.querySelectorAll('input[name="recWhen"]').forEach(r => { r.checked = r.value === mode; });
        const idle = { DRIVE_MODE: 'simple_state_driving', CONTINUOUS: 'simple_state_car_on', PROXIMITY_GUARD: 'simple_state_close' };
        const key = !this._modeLoaded ? '' : !on ? 'simple_state_off' : live === 'active' ? 'simple_state_recording'
            : live === 'errored' ? 'state_problem' : idle[mode];
        const text = key ? BYD.i18n.t('recording.' + key) : '';
        const state = document.getElementById('recDashState');
        // Unchanged text stays put, so a screen reader hears only real changes.
        if (state.textContent !== text) state.textContent = text;
        document.getElementById('recSimpleToday').textContent = this._todayCount == null ? ''
            : BYD.i18n.t('recording.simple_today', { n: this._todayCount });
        const storage = { INTERNAL: 'events.storage_internal', SD_CARD: 'events.storage_sd_card', USB: 'events.storage_usb' }[this._storageType];
        document.getElementById('recSimpleStorage').textContent = storage ? BYD.i18n.t(storage) : '';
    },

    onModeChange(mode) {
        this.config.recordingMode = mode;
        this.updateProximitySettingsVisibility();
        this.markChanged();
    },
    
    updateProximitySettingsVisibility() {
        const card = document.getElementById('proximitySettingsCard');
        if (card) {
            card.style.display = this.config.recordingMode === 'PROXIMITY_GUARD' ? 'block' : 'none';
        }
    },
    
    updatePreRecord(value) {
        this.config.proximityGuard.preRecordSeconds = parseInt(value);
        document.getElementById('preRecordValue').textContent = BYD.i18n.t('recording.unit_seconds', {n: value});
        document.getElementById('timelinePre').textContent = BYD.i18n.t('recording.unit_seconds', {n: value});
        this.markChanged();
    },

    updatePostRecord(value) {
        this.config.proximityGuard.postRecordSeconds = parseInt(value);
        document.getElementById('postRecordValue').textContent = BYD.i18n.t('recording.unit_seconds', {n: value});
        document.getElementById('timelinePost').textContent = BYD.i18n.t('recording.unit_seconds', {n: value});
        this.markChanged();
    },
    
    setBlindSpotTrigger(enabled) {
        this.config.proximityGuard.blindSpotTrigger = enabled === true;
        this.markChanged();
    },

    setTriggerLevel(value) {
        const sel = document.getElementById('triggerLevel');
        if (!sel || sel.value === value) return;
        sel.value = value;
        this.syncTriggerLevelBtns();
        this.markDirty();
    },

    syncTriggerLevelBtns() {
        const sel = document.getElementById('triggerLevel');
        const value = sel ? sel.value : 'RED';
        document.querySelectorAll('#triggerLevelBtns [data-value]').forEach((btn) => {
            const on = btn.getAttribute('data-value') === value;
            btn.classList.toggle('active', on);
            btn.setAttribute('aria-pressed', on ? 'true' : 'false');
        });
    },

    markDirty() {
        // Update triggerLevel from select when called
        const triggerLevel = document.getElementById('triggerLevel');
        if (triggerLevel) {
            this.config.proximityGuard.triggerLevel = triggerLevel.value;
        }
        this.markChanged();
    },

    setRecordingQuality(tier) {
        this.config.recordingQuality = tier;
        document.querySelectorAll('#recQualityBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === tier));
        this.renderActiveEstimate();
        this.markChanged();
    },

    // Capability metadata is advisory and stays outside the editable config.
    async refreshCodecAvailability() {
        if (document.hidden || !document.getElementById('codecAvailabilityNote') || this._codecRefreshPending) return;
        this._codecRefreshPending = true;
        try {
            const response = await fetch('/api/settings/quality');
            if (response.ok) {
                const data = await response.json();
                if (data.success) this.renderCodecAvailability(data.codecAvailability, data.recordingCodecRuntime);
            }
        } catch (e) { /* best-effort advisory */ }
        finally { this._codecRefreshPending = false; }
    },

    renderCodecAvailability(availability, runtime) {
        const note = document.getElementById('codecAvailabilityNote');
        if (!note) return;
        const translate = (key, fallback) => {
            const value = BYD.i18n && BYD.i18n.t && BYD.i18n.t(key);
            return value && value !== key ? value : fallback;
        };
        const runtimeNote = document.getElementById('codecRuntimeNote');
        if (runtimeNote) {
            const codec = runtime && runtime.codec;
            const message = codec === 'H264' && runtime.hevcFallback
                ? translate('recording.codec_runtime_fallback', 'Current encoder output: H.264 (session fallback from H.265).')
                : codec === 'H264' || codec === 'H265'
                    ? translate('recording.codec_runtime_output', 'Current encoder output:')
                        + ' ' + (codec === 'H264' ? 'H.264' : 'H.265')
                    : '';
            runtimeNote.hidden = !message;
            if (runtimeNote.textContent !== message) runtimeNote.textContent = message;
        }
        const known = value => value === true || value === false;
        note.hidden = !availability || (!known(availability.H264) && !known(availability.H265));
        if (note.hidden) {
            note.textContent = '';
            return;
        }
        const status = value => value === true
            ? translate('recording.codec_capability_advertised', 'hardware support advertised')
            : value === false
                ? translate('recording.codec_capability_missing', 'preferred encoder does not advertise hardware support')
                : translate('recording.codec_capability_unknown', 'support unknown');
        const scope = availability.stale === true
            ? translate('recording.codec_capability_stale',
                'Last known GPU recording capabilities (refresh pending; not a recording test):')
            : translate('recording.codec_capability_scope',
                'Saved driving and parked GPU recording settings (not a recording test):');
        const message = scope + ' H.264: ' + status(availability.H264) + '; H.265: ' + status(availability.H265);
        if (note.textContent !== message) note.textContent = message;
    },

    setCodec(codec) {
        this.config.recordingCodec = codec;
        document.querySelectorAll('#codecBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === codec));
        // Codec changes the bitrate→quality math; refresh tier subtitles +
        // active estimate so the UI labels track the new codec.
        this.renderActiveEstimate();
        this.markChanged();
    },

    setFps(fps) {
        const value = parseInt(fps, 10);
        if (!Number.isFinite(value) || value < 1 || value > 30) return;
        this.config.cameraFps = value;
        const slider = document.getElementById('cameraFpsSlider');
        if (slider) slider.value = String(value);
        const label = document.getElementById('cameraFpsValue');
        if (label) label.textContent = this.formatFps(value);
        // FPS shifts the qualityEquivalent labels (bits-per-pixel-frame).
        // Re-render the per-tier subtitle locally so the user sees the
        // shift before they hit Apply (server then re-derives on next GET).
        this.renderActiveEstimate();
        this.markChanged();
    },

    /** Clip segment length (minutes: 2/5/10). Shared key — applies to both
     *  recording axes. Persisted on Apply via the quality POST; takes effect
     *  on the next segment rotation (no encoder reinit). */
    setClipDuration(minutes) {
        var m = parseInt(minutes, 10);
        if (m !== 2 && m !== 5 && m !== 10) m = 2;
        this.config.segmentDurationMinutes = m;
        document.querySelectorAll('#clipDurationBtns .btn-toggle').forEach(function (btn) {
            btn.classList.toggle('active', btn.dataset.value === String(m));
        });
        this.markChanged();
    },

    /** Pick the matching tier entry from the server-supplied options table.
     *  All math (bitrate, MB/2min, qualityEquivalent for the active codec+fps)
     *  is precomputed there; we just look it up. Returns null if the tier
     *  isn't loaded yet. */
    estimateForTier(tier, fps) {
        const byFps = this.config.qualityOptionsByFps;
        const opts = (byFps && byFps[String(fps)]) || this.config.recordingQualityOptions || {};
        return opts[tier] || null;
    },

    /** Pull a fresh /api/settings/quality and update the local tier table.
     *  Called after a save that affects per-tier metadata (codec or fps). */
    async refetchQualityOptions() {
        try {
            const r = await fetch('/api/settings/quality');
            if (!r.ok) return;
            const data = await r.json();
            if (data && data.success) this.renderCodecAvailability(data.codecAvailability, data.recordingCodecRuntime);
            if (data && data.recordingQualityOptions) {
                this.config.recordingQualityOptions = data.recordingQualityOptions;
                this.config.qualityOptionsByFps = data.qualityOptionsByFps || null;
                this.renderActiveEstimate();
            }
        } catch (e) { /* best-effort */ }
    },

    /** Format a tier+codec into "2 Mbps · ~28.6 MB / 2 min · ~720p". */
    formatEstimate(est) {
        if (!est) return '—';
        const parts = [BYD.i18n.t('recording.unit_mbps', {n: (est.bitrateMbps != null ? est.bitrateMbps : '—')})];
        if (est.mbPer2Min != null) parts.push(BYD.i18n.t('recording.unit_mb_per_2min', {n: est.mbPer2Min}));
        if (est.qualityEquivalent) parts.push(est.qualityEquivalent);
        return parts.join(' · ');
    },

    renderActiveEstimate() {
        const el = document.getElementById('activeEstimate');
        if (!el) return;

        // Compute the *currently-selected* estimate locally — server's
        // activeRecordingEstimate is stale until next save. The tier options
        // table is keyed by tier name and already accounts for codec+fps.
        const currentTier = this.config.recordingQuality;
        const savedTier = this.savedConfig ? this.savedConfig.recordingQuality : currentTier;
        const currentFps = this.config.cameraFps;
        const savedFps = this.savedConfig ? this.savedConfig.cameraFps : currentFps;
        const currentEst = this.estimateForTier(currentTier, currentFps);
        const savedEst = this.estimateForTier(savedTier, savedFps);

        // If neither tier nor fps changed since save, show one line.
        // Otherwise show "saved → pending" so the user sees what changes.
        if ((currentTier === savedTier && currentFps === savedFps) || !savedEst) {
            el.textContent = this.formatEstimate(currentEst);
        } else {
            el.textContent = this.formatEstimate(savedEst)
                + BYD.i18n.t('recording.estimate_diff_arrow')
                + this.formatEstimate(currentEst);
        }

        const native = document.getElementById('nativeResolution');
        if (native && this.config.nativeResolution) {
            // The server sends this fixed English spec; show the translated one when it matches.
            const specKey = 'surveillance.native_mosaic_spec';
            const spec = BYD.i18n.t(specKey);
            native.textContent = (this.config.nativeResolution === '2560\u00d71920 mosaic \u00b7 4 \u00d7 1280\u00d7960 cameras'
                    && spec && spec !== specKey) ? spec : this.config.nativeResolution;
        }
    },

    renderFpsActual() {
        const row = document.getElementById('fpsClampRow');
        const el  = document.getElementById('fpsActual');
        if (!row || !el) return;
        const actual = this.config.cameraFpsActual;
        if (actual == null) { row.style.display = 'none'; return; }
        row.style.display = '';
        const requested = this.config.cameraFpsRequested;
        if (requested) {
            const key = 'recording.fps_clamp_note';
            const note = BYD.i18n.t(key, { actual: Math.round(actual), requested: requested });
            el.textContent = (note && note !== key) ? note : (this.config.cameraFpsClampNote || (actual + ' fps'));
        } else {
            const unit = BYD.i18n.t('recording.unit_fps', { n: actual });
            el.textContent = (unit && unit !== 'recording.unit_fps') ? unit : (actual + ' fps');
        }
    },

    /**
     * Look up the active bottom-tab id (status / capture / quality / oem).
     * Mirrors the helper on SurvSettings — kept inline here to avoid a hard
     * cross-module dependency between recording.js and surveillance.js.
     */
    _activeTabId: function () {
        try {
            var path = window.location.pathname || '';
            var idx = path.lastIndexOf('/');
            var page = idx >= 0 ? path.substring(idx + 1) : (path || 'index');
            var stored = window.localStorage.getItem('ot-active-tab-' + page);
            // A tab dropped from the manifest (Storage) can linger here; app-tabs.js then shows the first tab.
            var tabs = window.OT_TABS || [];
            for (var i = 0; stored && i < tabs.length; i++) {
                if (tabs[i] && tabs[i].id === stored) return stored;
            }
        } catch (e) {}
        var visible = document.querySelector('.bottom-tab.is-active');
        if (visible) return visible.getAttribute('data-tab-target') || 'capture';
        return 'capture';
    },

    saveSettings() {
        return this._enqueueWrite(() => this._saveSettingsNow());
    },

    async _saveSettingsNow() {
        if (!this._onePage()) return this._saveTab(this._activeTabId());
        // Quality last: a changed recording engine restarts the camera service.
        const dirty = this._tabDirty();
        let last = null, failed = false;
        for (const tab of ['capture', 'oem', 'quality']) {
            if (!dirty[tab]) continue;
            const result = await this._saveTab(tab, true);
            if (result) last = result;
            else failed = true;
        }
        // One message for the whole page; a group that failed has shown its own.
        if (last && !(failed && last.severity === 'success') && BYD.utils && BYD.utils.toast) {
            BYD.utils.toast(last.msg, last.severity);
        }
    },

    /** Resolves to its result message, or to nothing when the save failed; quiet leaves showing it to the caller. */
    async _saveTab(activeTab, quiet) {
        if (!this._tabLoaded(activeTab)) {
            this._toastNotLoaded();
            return;
        }
        const btn = document.getElementById('btnApply');
        const origHtml = btn ? btn.innerHTML : null;
        const savedBefore = this.savedConfig
            ? JSON.parse(JSON.stringify(this.savedConfig)) : null;
        if (btn) {
            btn.disabled = true;
            btn.innerHTML = '<span class="r-btn-spinner" aria-hidden="true"></span>' + (BYD.i18n.t('common.saving') || 'Saving…');
        }
        try {
            // Per-tab dispatch — each branch only writes endpoints whose data
            // could have been edited on the visible tab. Saves on Quality
            // tab no longer overwrite Storage/Proximity-Guard prefs the user
            // may have changed on another device while this tab was open.
            let qualityRejectedFields = [];
            let engineRestarting = false;
            const pickedMode = this.config.recordingMode;
            const prevFps = this.savedConfig ? this.savedConfig.cameraFps : 15;

            if (activeTab === 'quality') {
                // Single recording quality tier replaces the legacy parallel
                // recordingBitrate (LOW/MEDIUM/HIGH) + recordingQuality
                // (LOW/REDUCED/NORMAL) keys. Server still accepts the old
                // recordingBitrate key for backward compat, but we no longer
                // send it.
                // streamingQuality is owned by the camera controller (index.html)
                // — do not include it here so we don't overwrite a setting
                // the user changed on the live view.
                const qResp = await fetch('/api/settings/quality', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({
                        recordingQuality: this.config.recordingQuality,
                        recordingCodec: this.config.recordingCodec,
                        cameraFps: this.config.cameraFps,
                        segmentDurationMinutes: this.config.segmentDurationMinutes
                    })
                });
                const qData = await qResp.json();
                if (!qResp.ok || !qData || qData.success !== true) {
                    throw new Error((qData && qData.error) || ('quality ' + qResp.status));
                }
                // Surface field-level rejections in the final toast (instead
                // of firing a separate warn toast that collides with the
                // success toast at the end of saveSettings).
                if (qData.rejected && qData.rejected.length) {
                    qualityRejectedFields = qData.rejected.map(function (r) { return r.field; });
                }
                // Mirror codec + tier into the unified store so other pages
                // that read from there see the new values. Note: legacy
                // `bitrate` key is no longer written; the single `quality`
                // tier (ECONOMY..MAX) is the source of truth.
                // rectifyStrength rides the same POST so Apply persists the
                // slider value alongside codec/tier — debounced live POSTs
                // already pushed to the daemon, this is the durable write.
                var rectifyToSave = (typeof this.config.rectifyStrength === 'number')
                    ? this.config.rectifyStrength : 0;
                if (rectifyToSave < 0) rectifyToSave = 0;
                if (rectifyToSave > 100) rectifyToSave = 100;
                const unifiedData = { rectifyStrength: rectifyToSave,
                    outputWidth: this.normalizeDrivingOutput(this.config).outputWidth };
                if (qualityRejectedFields.indexOf('recordingCodec') === -1) {
                    unifiedData.codec = this.config.recordingCodec;
                }
                if (qualityRejectedFields.indexOf('recordingQuality') === -1) {
                    unifiedData.quality = this.config.recordingQuality;
                    unifiedData.recordingQuality = this.config.recordingQuality;
                }
                const uResp = await fetch('/api/settings/unified', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({
                        section: 'recording',
                        data: unifiedData
                    })
                });
                const uData = await uResp.json();
                if (!uResp.ok || !uData || uData.success !== true) {
                    throw new Error((uData && uData.error) || ('unified ' + uResp.status));
                }
                // Last, because a changed engine restarts the camera service.
                if (this.config.recordingEngine && savedBefore
                        && this.config.recordingEngine !== savedBefore.recordingEngine) {
                    const eResp = await fetch('/api/surveillance/config', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({ recordingEngine: this.config.recordingEngine })
                    });
                    const eData = await eResp.json();
                    if (!eResp.ok || !eData || eData.success !== true) {
                        throw new Error((eData && eData.error) || ('recording engine ' + eResp.status));
                    }
                    engineRestarting = eData.restarting === true;
                }
            } else if (activeTab === 'capture') {
                // On one page each tap saves the mode already: sending it again could undo a change made elsewhere.
                const savedMode = this.savedConfig && this.savedConfig.recordingMode;
                if (!this._onePage() || pickedMode !== savedMode) {
                    this._rememberMode(savedMode);
                    await this._postMode(pickedMode);
                }
                const proxResp = await fetch('/api/settings/unified', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({
                        section: 'proximityGuard',
                        data: this.config.proximityGuard
                    })
                });
                const proxData = await proxResp.json();
                if (!proxResp.ok || !proxData || proxData.success !== true) {
                    throw new Error((proxData && proxData.error) || ('proximity guard ' + proxResp.status));
                }
            } else if (activeTab === 'oem') {
                const oemMode = this.config.oemRecordingMode || 'off';
                const oemBody = { recordingMode: oemMode };
                // Frame-rate fields only when the user changed them, so an untouched
                // stored value (e.g. 25) is never rewritten.
                const sc = this.savedConfig;
                if (this._oemFpsLoaded && sc && (this.config.oemFpsMode !== sc.oemFpsMode
                        || this.config.oemFps !== sc.oemFps)) {
                    oemBody.fpsMode = this.config.oemFpsMode;
                    if (this.config.oemFpsMode !== 'follow') oemBody.fps = this.config.oemFps;
                }
                if (this._oemFpsLoaded && sc && this.config.oemProximityIdle !== sc.oemProximityIdle) {
                    oemBody.proximityIdleThrottle = !!this.config.oemProximityIdle;
                }
                let oemErr = null;
                try {
                    const oemResp = await fetch('/api/oem-dashcam/config', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify(oemBody)
                    });
                    const oemData = await oemResp.json();
                    if (!oemResp.ok || !oemData || oemData.success !== true) {
                        throw new Error((oemData && oemData.error)
                            || ('oem ' + oemResp.status));
                    }
                } catch (e) {
                    oemErr = e;
                }
                // Always re-hydrate so the radio reflects the daemon's
                // actual mode (whether the POST succeeded or not). Without
                // this, a rejected mode change leaves the picker showing a
                // value the server refused to accept.
                // A rejected pick is dropped, so no later load can keep showing it.
                if (oemErr && this.savedConfig) {
                    this.config.oemRecordingMode = this.savedConfig.oemRecordingMode;
                    this.config.oemFpsMode = this.savedConfig.oemFpsMode;
                    this.config.oemFps = this.savedConfig.oemFps;
                    this.config.oemProximityIdle = this.savedConfig.oemProximityIdle;
                }
                if (!oemErr && oemMode !== 'off') this._pollOemDashcamUntilSettled();
                else { try { await this.loadOemDashcam(true); } catch (_) {} }
                if (oemErr) throw oemErr;
            } else {
                // Status tab is read-only (declared readOnly: true in the
                // OT_TABS manifest), so app-tabs.js hides the Apply button
                // there. Defensive: nothing to save → no-op.
            }

            // Only this tab was posted, so other tabs' edits keep their baseline and stay pending.
            const baselineBefore = this.savedConfig;
            this.savedConfig = JSON.parse(JSON.stringify(this.config));
            if (baselineBefore) {
                Object.keys(this._recTabFieldMap).forEach(tabId => {
                    if (tabId === activeTab) return;
                    this._recTabFieldMap[tabId].forEach(field => {
                        if (!Object.prototype.hasOwnProperty.call(baselineBefore, field)) return;
                        const v = baselineBefore[field];
                        this.savedConfig[field] = (v === undefined) ? v : JSON.parse(JSON.stringify(v));
                    });
                });
            }
            // A mode tapped during this save is not saved yet.
            if (activeTab === 'capture') this.savedConfig.recordingMode = pickedMode;
            if (activeTab === 'quality' && savedBefore) {
                qualityRejectedFields.forEach(field => {
                    if (Object.prototype.hasOwnProperty.call(savedBefore, field)) {
                        this.savedConfig[field] = savedBefore[field];
                    }
                });
            }
            this.hasUnsavedChanges = false;
            // Update timestamp to prevent immediate reload overwriting our changes
            this.lastConfigTimestamp = Date.now();
            this.markChanged();
            // savedConfig caught up to config — re-render so the "saved →
            // pending" arrow disappears and the new value is the new baseline.
            this.renderActiveEstimate();
            // If quality tab changes touched codec or fps, the per-tier
            // qualityEquivalent shifts. Refetch the options table so the
            // subtitle text matches the new active codec/fps.
            if (activeTab === 'quality') {
                this.refetchQualityOptions();
            }

            // Refresh the Today counter after saving.
            setTimeout(() => this.loadTodayCount(), 1000);

            // Toast policy: a single toast at the end of save. Severity is
            // derived from the most-pessimistic outcome — if the server kept
            // ANY field at its prior value (rejected[]), we show 'warn'. If
            // ALL submitted recording knobs were rejected we don't claim
            // "applied". Otherwise success path is unchanged.
            let msg;
            let severity = 'success';
            if (activeTab === 'quality' && qualityRejectedFields.length) {
                const fields = qualityRejectedFields.join(', ');
                const submittedQualityFieldCount = 4; // recordingQuality, recordingCodec, cameraFps, segmentDurationMinutes
                if (qualityRejectedFields.length >= submittedQualityFieldCount) {
                    msg = BYD.i18n.t('recording.values_rejected_all', {fields: fields}) || ('No changes applied — values rejected: ' + fields);
                    severity = 'error';
                } else {
                    msg = BYD.i18n.t('recording.kept_old_values', {applied: BYD.i18n.t('recording.settings_applied'), fields: fields})
                        || (BYD.i18n.t('recording.settings_applied') + ' — but kept old values for: ' + fields);
                    severity = 'warn';
                }
            } else {
                msg = BYD.i18n.t('recording.settings_applied');
                if (activeTab === 'quality' && this.config.recordingCodec === 'H265') {
                    msg += ' - ' + BYD.i18n.t('recording.h265_next_recording');
                }
                if (activeTab === 'quality' && this.config.cameraFps !== prevFps) {
                    msg += ' - ' + BYD.i18n.t('recording.fps_next_acc_on');
                }
                if (engineRestarting) {
                    msg += ' - ' + BYD.i18n.t('recording.recording_engine_restarting');
                }
            }

            if (!quiet && BYD.utils && BYD.utils.toast) BYD.utils.toast(msg, severity);
            return { msg, severity };
        } catch (e) {
            console.error('recording.saveSettings error:', e);
            if (BYD.utils && BYD.utils.toast) BYD.utils.toast(BYD.i18n.t('recording.save_settings_failed'), 'error');
        } finally {
            if (btn) {
                btn.innerHTML = origHtml;
                // markChanged() reapplies disabled-state based on dirty flag.
                this.markChanged();
            }
        }
    },

    // ==================== Telemetry Overlay ====================

    // Cached field catalog (list of selectable keys) + last-known fields per
    // flow, so a checklist edit can POST the whole flow array back.
    _telemetryCatalog: null,
    _telemetryFields: { accOn: [], surveillance: [], oemDashcam: [] },
    // Field edits auto-POST, so hasUnsavedChanges never trips and the 10s
    // reloadConfig poller can re-render a grid between a click and its POST,
    // visually reverting the checkbox. Skip re-rendering while one is in flight.
    _telemetryFieldPostInFlight: 0,

    async loadTelemetryOverlay() {
        const writeVersion = this._telemetryWriteVersion;
        try {
            const resp = await fetch('/api/settings/telemetry-overlay');
            const data = await resp.json();
            if (data.success && writeVersion === this._telemetryWriteVersion) {
                const toggle = document.getElementById('telemetryOverlayEnabled');
                if (toggle) toggle.checked = data.enabled || false;
                this._telemetryCatalog = data.fieldCatalog || null;
                if (data.fields) this._telemetryFields = data.fields;
                // Render the ACC-on flow checklist and reflect enabled state.
                this.renderTelemetryFields('accOn', 'telemetryFieldsAccOnGrid');
                this.updateTelemetryFieldsVisibility('accOn', !!(toggle && toggle.checked));
                // Re-render the OEM grid too: it shares this catalog and may have
                // rendered empty if loadOemDashcam won the init race.
                const oemCb = document.getElementById('oemTelemetryOverlay');
                if (oemCb) {
                    this.renderTelemetryFields('oemDashcam', 'telemetryFieldsOemDashcamGrid');
                    this.updateTelemetryFieldsVisibility('oemDashcam', !!oemCb.checked);
                }
            }
        } catch (e) {
            console.warn('Failed to load telemetry overlay state:', e);
        }
    },

    // Human-readable label for a field key. Uses i18n when present, falls back
    // to a built-in English map so the checklist is never blank.
    telemetryFieldLabel(key) {
        const fallback = {
            speed: 'Speed', gear: 'Gear', accelPedal: 'Accelerator',
            brakePedal: 'Brake', seatbeltDriver: 'Driver seatbelt',
            seatbeltPassenger: 'Passenger seatbelt', turnSignals: 'Turn signals',
            timestamp: 'Date & time', batteryPercent: 'Battery %',
            voltage12v: '12V battery voltage', lowBeam: 'Low beam',
            highBeam: 'High beam', location: 'GPS location',
            vin: 'VIN'
        };
        const i18nKey = 'recording.telemetry_field_' + key;
        const t = (BYD.i18n && BYD.i18n.t) ? BYD.i18n.t(i18nKey) : null;
        return (t && t !== i18nKey) ? t : (fallback[key] || key);
    },

    // Build the chip grid for a flow from the cached catalog + selection.
    // Reuses the .checkbox-item chip look (hidden input + .active state).
    renderTelemetryFields(flow, gridId) {
        const grid = document.getElementById(gridId);
        if (!grid || !this._telemetryCatalog) return;
        // Don't repaint over an edit whose POST hasn't landed yet.
        if (this._telemetryFieldPostInFlight > 0) return;
        const selected = new Set(this._telemetryFields[flow] || []);
        grid.innerHTML = '';
        this._telemetryCatalog.forEach(f => {
            const id = 'telField_' + flow + '_' + f.key;
            const label = document.createElement('label');
            label.className = 'checkbox-item' + (selected.has(f.key) ? ' active' : '');
            const cb = document.createElement('input');
            cb.type = 'checkbox';
            cb.id = id;
            cb.checked = selected.has(f.key);
            cb.addEventListener('change', () => {
                label.classList.toggle('active', cb.checked);
                this.toggleTelemetryField(flow, f.key, cb.checked, gridId);
            });
            const span = document.createElement('span');
            span.textContent = this.telemetryFieldLabel(f.key);
            label.appendChild(cb);
            label.appendChild(span);
            grid.appendChild(label);
        });
    },

    updateTelemetryFieldsVisibility(flow, visible) {
        const wrap = document.getElementById('telemetryFields'
            + flow.charAt(0).toUpperCase() + flow.slice(1));
        if (wrap) wrap.style.display = visible ? '' : 'none';
    },

    // Collect the currently-checked keys for a flow from the DOM grid.
    _collectFlowFields(flow, gridId) {
        const grid = document.getElementById(gridId);
        const keys = [];
        if (grid) {
            grid.querySelectorAll('input[type=checkbox]').forEach(cb => {
                if (cb.checked) keys.push(cb.id.replace('telField_' + flow + '_', ''));
            });
        }
        return keys;
    },

    async toggleTelemetryField(flow, key, checked, gridId) {
        if (!this._hydrated) return;
        const field = document.getElementById('telField_' + flow + '_' + key);
        if (field) field.disabled = true;
        const keys = this._collectFlowFields(flow, gridId);
        this._telemetryFields[flow] = keys;
        const body = { fields: {} };
        body.fields[flow] = keys;
        this._telemetryFieldPostInFlight++;
        let failed = false;
        try {
            const data = await this._postTelemetry(body);
            failed = !data;
            if (data && data.fields) this._telemetryFields = data.fields;
        } finally {
            this._telemetryFieldPostInFlight--;
            if (field) field.disabled = false;
            if (this._telemetryFieldPostInFlight === 0) {
                if (failed) {
                    await this.loadTelemetryOverlay();
                } else {
                    this.renderTelemetryFields('accOn', 'telemetryFieldsAccOnGrid');
                    this.renderTelemetryFields('oemDashcam', 'telemetryFieldsOemDashcamGrid');
                }
            }
        }
    },

    async toggleTelemetryOverlay() {
        const toggle = document.getElementById('telemetryOverlayEnabled');
        if (!toggle || !this._hydrated || toggle.disabled) return;
        const enabled = toggle.checked;
        toggle.disabled = true;
        try {
            const data = await this._postTelemetry({ enabled });
            if (data) {
                toggle.checked = data.enabled;
                this.updateTelemetryFieldsVisibility('accOn', !!data.enabled);
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(data.enabled ? BYD.i18n.t('recording.telemetry_overlay_enabled') : BYD.i18n.t('recording.telemetry_overlay_disabled'), 'success');
                }
            } else {
                toggle.checked = !enabled;
                if (BYD.utils && BYD.utils.toast) BYD.utils.toast(BYD.i18n.t('recording.overlay_update_failed'), 'error');
            }
        } catch (e) {
            toggle.checked = !enabled;
            if (BYD.utils && BYD.utils.toast) BYD.utils.toast(BYD.i18n.t('recording.overlay_update_failed'), 'error');
        } finally {
            toggle.disabled = false;
        }
    },

    // ==================== Audio Recording ====================
    //
    // Toggles cabin-mic capture in the app process. Capture only fires
    // while the daemon is in an ACC-on recording mode; surveillance
    // recordings are never audio-muxed regardless of this toggle.

    async loadAudioRecording() {
        if (this._audioWritesPending > 0) return;
        const writeVersion = this._audioWriteVersion;
        try {
            const resp = await fetch('/api/settings/audio-recording');
            const data = await resp.json();
            if (data.success
                    && this._audioWritesPending === 0
                    && writeVersion === this._audioWriteVersion) {
                this._setAudioToggles({ checked: data.enabled || false });
            }
        } catch (e) {
            console.warn('Failed to load audio-recording state:', e);
        }
    },

    /** Classic's switch and the new interface's show the same setting. */
    _setAudioToggles(props) {
        ['audioRecordingEnabled', 'recSound'].forEach(id => {
            const el = document.getElementById(id);
            if (el) Object.assign(el, props);
        });
    },

    async toggleAudioRecording(toggle) {
        if (!toggle || !this._hydrated || toggle.disabled) return;
        const enabled = toggle.checked;
        this._audioWriteVersion++;
        this._audioWritesPending++;
        this._setAudioToggles({ disabled: true });
        try {
            const data = await this._postJson('/api/settings/audio-recording', { enabled });
            if (data) {
                this._setAudioToggles({ checked: data.enabled });
                if (BYD.utils && BYD.utils.toast) {
                    const key = data.enabled ? 'recording.audio_enabled_toast' : 'recording.audio_disabled_toast';
                    BYD.utils.toast(BYD.i18n.t(key), 'success');
                }
            } else {
                this._setAudioToggles({ checked: !enabled });
                if (BYD.utils && BYD.utils.toast) BYD.utils.toast(BYD.i18n.t('recording.audio_update_failed'), 'error');
            }
        } catch (e) {
            this._setAudioToggles({ checked: !enabled });
            if (BYD.utils && BYD.utils.toast) BYD.utils.toast(BYD.i18n.t('recording.audio_update_failed'), 'error');
        } finally {
            this._audioWritesPending--;
            this._setAudioToggles({ disabled: false });
        }
    },

    async toggleListAdvanced() {
        const toggle = document.getElementById('recordingsListAdvanced');
        if (!toggle || !this._hydrated || toggle.disabled) return;
        const on = toggle.checked;
        this._listAdvancedWrites++;
        toggle.disabled = true;
        const data = await this._postJson('/api/settings/unified', { section: 'recordings', data: { listAdvanced: on } });
        this._listAdvancedWrites--;
        toggle.disabled = false;
        if (!data) {
            toggle.checked = !on;
            BYD.core.toast(BYD.i18n.t('events.view_save_failed'), 'error');
        }
    },

    async toggleAudioHoldInPark() {
        const toggle = document.getElementById('audioHoldInPark');
        if (!toggle || !this._hydrated || toggle.disabled) return;
        const on = toggle.checked;
        this._audioHoldWrites++;
        toggle.disabled = true;
        const data = await this._postJson('/api/settings/unified', { section: 'recording', data: { audioHoldInPark: on } });
        this._audioHoldWrites--;
        toggle.disabled = false;
        if (!data) {
            toggle.checked = !on;
            if (BYD.utils && BYD.utils.toast) BYD.utils.toast(BYD.i18n.t('recording.audio_update_failed'), 'error');
        }
    },

    // ==================== Geocoding (Place Tagging) ====================
    //
    // Per-flow split — this page controls the "recording" flow (dashcam +
    // proximity guard). The surveillance.html page exposes the matching
    // surveillance flow toggles. Both pages share the advanced custom
    // Nominatim URL field; whichever page writes last wins.
    //
    // Toggling at any time is safe — the recorder reads both per-flow
    // preferences on every captureStartLocationSnapshot() call, so a flip
    // mid-recording takes effect at the next rotation/start.

    async loadGeocoding() {
        if (this._geocodingWritesPending > 0) return false;
        const writeVersion = this._geocodingWriteVersion;
        try {
            const resp = await fetch('/api/settings/geocoding');
            const data = await resp.json();
            if (!data.success
                    || this._geocodingWritesPending > 0
                    || writeVersion !== this._geocodingWriteVersion) return false;
            const recCfg = data.recording || {};
            const advCfg = data.advanced || {};
            const swEnabled = document.getElementById('geocodingEnabled');
            const swEmbedLocation = document.getElementById('geocodingEmbedLocation');
            const swOnline = document.getElementById('geocodingOnline');
            const inputUrl = document.getElementById('geocodingCustomUrl');
            if (swEnabled) swEnabled.checked = !!recCfg.enabled;
            if (swEmbedLocation) swEmbedLocation.checked = !!recCfg.embedLocation;
            if (swOnline) {
                swOnline.checked = !!recCfg.allowOnline;
                swOnline.disabled = !recCfg.enabled;
            }
            if (inputUrl) {
                inputUrl.value = advCfg.customNominatimBase || '';
                inputUrl.disabled = !recCfg.enabled;
            }
            this._geocodingLoaded = true;
            return true;
        } catch (e) {
            console.warn('Failed to load geocoding state:', e);
            return false;
        }
    },

    async _postGeocoding(delta) {
        this._geocodingWriteVersion++;
        this._geocodingWritesPending++;
        try {
            return await this._postJson('/api/settings/geocoding', delta);
        } finally {
            this._geocodingWritesPending--;
        }
    },

    async _reloadGeocodingWhenIdle() {
        let queue;
        do {
            queue = this._writeQueue;
            await queue;
            await Promise.resolve();
        } while (queue !== this._writeQueue || this._geocodingWritesPending > 0);
        return this.loadGeocoding();
    },

    async toggleGeocodingEnabled() {
        const sw = document.getElementById('geocodingEnabled');
        const swOnline = document.getElementById('geocodingOnline');
        const inputUrl = document.getElementById('geocodingCustomUrl');
        if (!sw || !this._hydrated || sw.disabled) return;
        const enabled = sw.checked;
        sw.disabled = true;
        if (swOnline) swOnline.disabled = true;
        if (inputUrl) inputUrl.disabled = true;
        try {
            const result = await this._postGeocoding({ recording: { enabled } });
            if (result) {
                // Echoed authoritative state — UI mirrors what the daemon wrote.
                const rec = result.recording || {};
                sw.checked = !!rec.enabled;
                if (BYD.utils && BYD.utils.toast) {
                    const key = rec.enabled
                        ? 'recording.geocoding_enabled_toast'
                        : 'recording.geocoding_disabled_toast';
                    BYD.utils.toast(BYD.i18n.t(key), 'success');
                }
            } else {
                sw.checked = !enabled;
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(BYD.i18n.t('recording.geocoding_update_failed'), 'error');
                }
            }
        } finally {
            sw.disabled = false;
            if (swOnline) swOnline.disabled = !sw.checked;
            if (inputUrl) inputUrl.disabled = !sw.checked;
        }
    },

    async toggleGeocodingEmbedLocation() {
        const sw = document.getElementById('geocodingEmbedLocation');
        if (!sw || !this._hydrated || sw.disabled) return;
        const embedLocation = sw.checked;
        sw.disabled = true;
        try {
            const result = await this._postGeocoding({ recording: { embedLocation } });
            if (result && result.recording) {
                sw.checked = !!result.recording.embedLocation;
            } else {
                sw.checked = !embedLocation;
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(BYD.i18n.t('recording.geocoding_update_failed'), 'error');
                }
            }
        } finally {
            sw.disabled = false;
        }
    },

    async toggleGeocodingOnline() {
        const sw = document.getElementById('geocodingOnline');
        if (!sw || !this._hydrated || sw.disabled) return;
        const allowOnline = sw.checked;
        sw.disabled = true;
        try {
            const result = await this._postGeocoding({ recording: { allowOnline } });
            if (result && result.recording) {
                sw.checked = !!result.recording.allowOnline;
            } else {
                sw.checked = !allowOnline;
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(BYD.i18n.t('recording.geocoding_update_failed'), 'error');
                }
            }
        } finally {
            sw.disabled = !document.getElementById('geocodingEnabled').checked;
        }
    },

    async saveGeocodingCustomUrl() {
        const input = document.getElementById('geocodingCustomUrl');
        if (!input || !this._hydrated || input.disabled) return;
        const url = (input.value || '').trim();
        input.disabled = true;
        try {
            const result = await this._postGeocoding({
                advanced: { customNominatimBase: url }
            });
            if (result && result.advanced) {
                input.value = result.advanced.customNominatimBase || '';
            } else {
                await this._reloadGeocodingWhenIdle();
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(BYD.i18n.t('recording.geocoding_update_failed'), 'error');
                }
            }
        } finally {
            input.disabled = !document.getElementById('geocodingEnabled').checked;
        }
    },

    // ==================== Native DVR (com.byd.cdr) ====================
    //
    // Toggles the factory dashcam package. When disabled, our OEM Dashcam
    // pipeline owns the AVMCamera without contention. The card is hidden
    // entirely when the package isn't installed (state === 'not_installed')
    // — distinguishes "no DVR sensor on this vehicle" from "DVR present but
    // currently active".

    _renderNativeDvrCard(state) {
        const card = document.getElementById('nativeDvrCard');
        const label = document.getElementById('nativeDvrStatusLabel');
        const btn = document.getElementById('nativeDvrToggleBtn');
        if (!card || !label || !btn) return;
        if (state === 'not_installed') {
            card.style.display = 'none';
            return;
        }
        // If the OEM run has already gated the card hidden because the
        // camera id isn't configured, don't resurrect it from a parallel
        // /api/oem-dashcam/native-dvr/status load that came back after
        // loadOemDashcam.
        if (this._oemIdUnset !== true) {
            card.style.display = '';
        }
        if (state === 'disabled') {
            label.setAttribute('data-i18n', 'oem_dashcam.native_dvr_status_disabled');
            label.textContent = (BYD.i18n && BYD.i18n.t)
                ? BYD.i18n.t('oem_dashcam.native_dvr_status_disabled')
                : 'Status: Disabled by OverDrive';
            btn.setAttribute('data-i18n', 'oem_dashcam.native_dvr_enable');
            btn.textContent = (BYD.i18n && BYD.i18n.t)
                ? BYD.i18n.t('oem_dashcam.native_dvr_enable')
                : 'Re-enable BYD dashcam app';
            // Re-enable is a benign action — keep the primary visual treatment.
            btn.classList.remove('btn-danger');
            btn.classList.add('btn-primary');
            btn.dataset.action = 'enable';
        } else {
            // 'enabled' (default)
            label.setAttribute('data-i18n', 'oem_dashcam.native_dvr_status_enabled');
            label.textContent = (BYD.i18n && BYD.i18n.t)
                ? BYD.i18n.t('oem_dashcam.native_dvr_status_enabled')
                : 'Status: Enabled';
            btn.setAttribute('data-i18n', 'oem_dashcam.native_dvr_disable');
            btn.textContent = (BYD.i18n && BYD.i18n.t)
                ? BYD.i18n.t('oem_dashcam.native_dvr_disable')
                : 'Disable BYD dashcam app';
            btn.classList.remove('btn-primary');
            btn.classList.add('btn-danger');
            btn.dataset.action = 'disable';
        }
    },

    async loadNativeDvr() {
        try {
            const resp = await fetch('/api/oem-dashcam/native-dvr/status');
            const data = await resp.json();
            if (data && data.success) {
                this._renderNativeDvrCard(data.state || 'enabled');
                this._nativeDvrLoaded = true;
            }
        } catch (e) {
            console.warn('Failed to load native DVR state:', e);
        }
    },

    async toggleNativeDvr() {
        const btn = document.getElementById('nativeDvrToggleBtn');
        if (!btn) return;
        const action = btn.dataset.action === 'enable' ? 'enable' : 'disable';
        const url = '/api/oem-dashcam/native-dvr/' + action;
        // Disable the button mid-shell to prevent double-click double-pm.
        btn.disabled = true;
        try {
            const resp = await fetch(url, { method: 'POST' });
            const data = await resp.json();
            const newState = (data && data.state) || 'enabled';
            this._renderNativeDvrCard(newState);
            if (BYD.utils && BYD.utils.toast) {
                if (data && data.success) {
                    const key = action === 'disable'
                        ? 'oem_dashcam.native_dvr_disable_toast'
                        : 'oem_dashcam.native_dvr_enable_toast';
                    BYD.utils.toast(BYD.i18n.t(key), 'success');
                } else {
                    BYD.utils.toast(
                        (data && data.error) || BYD.i18n.t('common.error'),
                        'error');
                }
            }
        } catch (e) {
            console.warn('Native DVR toggle failed:', e);
            if (BYD.utils && BYD.utils.toast) {
                BYD.utils.toast(BYD.i18n.t('common.error'), 'error');
            }
        } finally {
            btn.disabled = false;
        }
    },

    /**
     * OEM Dashcam settings card. Hidden until /api/settings/quality reports
     * an `oemDashcam.oemDashcamCameraId >= 0` (i.e. the user has picked a
     * camera id in the camera-mapping dialog). When visible, the user can
     * toggle the feature and set ACC-off behaviour. Settings persist to the
     * `oemDashcam` UCM section; the daemon-side pipeline lifecycle reads
     * them at boot/start.
     *
     * Until Phase B (daemon-side pipeline lifecycle) lands, the toggle
     * persists config and shows a "pipeline not yet available" hint so the
     * user knows the recorder isn't actually running yet.
     */
    async loadOemDashcam(forceServerMode) {
        // Token-based dedup so concurrent loads (visibilitychange +
        // 10s reload + post-toggle poll's terminal refresh) can't
        // race: only the most-recently-started load mutates DOM.
        const myToken = (this._oemLoadToken || 0) + 1;
        this._oemLoadToken = myToken;
        const cardForBusy = document.getElementById('oemDashcamCard');
        const selectorForBusy = cardForBusy ? cardForBusy.querySelector('.mode-selector') : null;
        if (selectorForBusy) {
            selectorForBusy.setAttribute('aria-busy', 'true');
            selectorForBusy.setAttribute('data-hydrating', 'true');
        }
        // Captured by the finally so the badge clobber path can
        // distinguish "this run early-returned because the camera id
        // is unset" (badge MUST stay hidden) from "this run completed
        // a normal hydration" (badge re-armed and visible).
        let runIsIdUnset = false;
        try {
            // First fetch is the gate (oemDashcamCameraId < 0 ⇒ early
            // return). Once we know the card is rendered, fire the two
            // independent fetches (config + telemetry overlay) in parallel
            // — they have no read-order dependency.
            const qres = await fetch('/api/settings/quality');
            const qdata = await qres.json();
            if (this._oemLoadToken !== myToken) return;   // superseded
            const oem = qdata && qdata.oemDashcam;
            const card = document.getElementById('oemDashcamCard');
            if (!card) return;
            const idUnset = !oem
                || typeof oem.oemDashcamCameraId !== 'number'
                || oem.oemDashcamCameraId < 0;
            // Cached on `this` so the parallel _renderNativeDvrCard()
            // race-in (loadNativeDvr's fetch resolves AFTER this run
            // hides the card) and the loadOemDashcam catch path can
            // both observe the latest id-unset state.
            this._oemIdUnset = idUnset;
            const idUnsetRow = document.getElementById('oemDashcamIdUnsetRow');
            if (idUnsetRow) idUnsetRow.style.display = idUnset ? '' : 'none';
            const modeRow = document.getElementById('oemRecordingModeRow');
            const modeSelector = card.querySelector('.mode-selector');
            const telRow = document.getElementById('oemTelemetryOverlayRow');
            const statusRow = document.getElementById('oemPipelineStatusRow');
            [modeRow, modeSelector, telRow, statusRow].forEach(el => {
                if (el) el.style.display = idUnset ? 'none' : '';
            });
            if (idUnset) {
                ['oemFpsRow', 'oemProximityIdleRow'].forEach(id => {
                    const el = document.getElementById(id);
                    if (el) el.style.display = 'none';
                });
            }
            // Native DVR card hides when there's no OEM camera id — the
            // factory dashcam disable is meaningless without an OEM
            // pipeline to take its place.
            const nativeDvrCard = document.getElementById('nativeDvrCard');
            if (nativeDvrCard && idUnset) nativeDvrCard.style.display = 'none';
            // Status badge is meaningless when no camera id is configured —
            // hide it so the card-header doesn't show a stale "Idle" green
            // pill next to "Camera ID not configured".
            const idUnsetBadge = document.getElementById('oemPipelineBadge');
            if (idUnsetBadge) idUnsetBadge.style.display = idUnset ? 'none' : '';
            if (idUnset) { runIsIdUnset = true; return; }

            const telemetryWriteVersion = this._telemetryWriteVersion;
            const [sdata, tdata] = await Promise.all([
                fetch('/api/oem-dashcam/config').then(r => r.json()).catch(() => ({})),
                fetch('/api/settings/telemetry-overlay').then(r => r.json()).catch(() => ({})),
            ]);
            if (this._oemLoadToken !== myToken) return;   // superseded
            // Validate the server-reported mode against the known set;
            // fall back to 'off' so a typo / older daemon never leaves
            // the radio group with NO selection (which is the visual
            // "default not selected" the user reported).
            let mode = (sdata && sdata.recordingMode) ? String(sdata.recordingMode).toLowerCase() : 'off';
            if (mode !== 'off' && mode !== 'continuous' && mode !== 'smart') mode = 'off';
            // Mirror onto this.config so the dirty diff has a stable key
            // to compare against. The savedConfig snapshot is updated too
            // so a fresh load doesn't immediately mark the OEM tab dirty.
            // An unsaved pick survives: this load re-runs on every reload and OEM-tab activation.
            const oemPickPending = !forceServerMode && !!this.savedConfig
                && this.config.oemRecordingMode !== this.savedConfig.oemRecordingMode;
            if (oemPickPending) {
                this.savedConfig.oemRecordingMode = mode;
                mode = this.config.oemRecordingMode;
                this.markChanged();
            } else {
                this.config.oemRecordingMode = mode;
                if (this.savedConfig) this.savedConfig.oemRecordingMode = mode;
            }
            // Clear any prior checked state so we don't end up with two
            // radios pretending to be selected (paranoia — radio groups
            // already enforce one-of, but explicit reset survives DOM
            // clones / replaceChild churn).
            document.querySelectorAll('input[name="oemRecordingMode"]').forEach(function (r) {
                r.checked = (r.value === mode);
                const card = r.closest('.mode-option').querySelector('.mode-card');
                if (card) card.classList.toggle('mode-card-active', r.checked);
            });
            this._hydrateOemFps(sdata, forceServerMode);
            // Hydrated — drop the dim/busy state.
            const selector = card.querySelector('.mode-selector');
            if (selector) {
                selector.removeAttribute('aria-busy');
                selector.removeAttribute('data-hydrating');
            }

            const telCb = document.getElementById('oemTelemetryOverlay');
            if (telemetryWriteVersion === this._telemetryWriteVersion) {
                if (telCb) telCb.checked = !!(tdata && tdata.oemDashcamEnabled);
                // OEM field checklist mirrors the ACC-on one but its own flow.
                // Seed the shared cache from this response: both loaders run in one
                // Promise.all, so loadTelemetryOverlay may not have populated it yet
                // and the grid would render empty with nothing to retry it.
                if (tdata && tdata.fieldCatalog) this._telemetryCatalog = tdata.fieldCatalog;
                if (tdata && tdata.fields) this._telemetryFields = tdata.fields;
                this.renderTelemetryFields('oemDashcam', 'telemetryFieldsOemDashcamGrid');
                this.updateTelemetryFieldsVisibility('oemDashcam', !!(telCb && telCb.checked));
            }

            BYD.oemDashcamSettings.renderStatus(this, mode, sdata,
                'oem_dashcam.status_hint_continuous_recording',
                'oem_dashcam.status_hint_smart_recording');
        } catch (e) {
            console.warn('Failed to load OEM dashcam settings:', e);
            BYD.oemDashcamSettings.loadFailed(this, myToken);
        } finally {
            BYD.oemDashcamSettings.finishLoad(this, myToken, selectorForBusy, runIsIdUnset);
        }
    },

    _pollOemDashcamUntilSettled() {
        BYD.oemDashcamSettings.poll(this);
    },

    async toggleOemTelemetryOverlay() {
        const cb = document.getElementById('oemTelemetryOverlay');
        if (!cb || !this._hydrated || cb.disabled) return;
        const enabled = !!cb.checked;
        cb.disabled = true;
        try {
            // Write only the OEM-specific key. Pano's panoEnabled stays at
            // whatever the user set elsewhere — that's the entire point of
            // the per-pipeline split.
            const data = await this._postTelemetry({
                oemDashcamEnabled: enabled
            });
            if (!data) {
                cb.checked = !enabled;
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(BYD.i18n.t('common.error'), 'error');
                }
            } else {
                const applied = data.oemDashcamEnabled == null
                    ? enabled : !!data.oemDashcamEnabled;
                cb.checked = applied;
                this.updateTelemetryFieldsVisibility('oemDashcam', applied);
            }
        } catch (e) {
            cb.checked = !enabled;
            console.warn('OEM telemetry overlay toggle failed:', e);
            // Surface the failure to the user — a silent revert of the
            // checkbox state would feel like the click was ignored.
            if (BYD.utils && BYD.utils.toast) {
                BYD.utils.toast(BYD.i18n.t('common.error'), 'error');
            }
        } finally {
            cb.disabled = false;
        }
    },

    setOemRecordingMode(mode) {
        if (mode !== 'off' && mode !== 'continuous' && mode !== 'smart') return;
        this.config.oemRecordingMode = mode;
        document.querySelectorAll('input[name="oemRecordingMode"]').forEach(function (r) {
            r.checked = (r.value === mode);
            const card = r.closest('.mode-option').querySelector('.mode-card');
            if (card) card.classList.toggle('mode-card-active', r.value === mode);
        });
        this._renderOemFps();
        this.markChanged();
    },

    /** Hydrate the OEM frame-rate fields; an unsaved pick survives a reload. */
    _hydrateOemFps(sdata, forceServerMode) {
        if (!sdata || (sdata.fpsMode !== 'follow' && sdata.fpsMode !== 'fixed')) {
            this._renderOemFps();
            return;
        }
        this._oemFollowEncodeFps = typeof sdata.followEncodeFps === 'number' ? sdata.followEncodeFps : null;
        this._oemFollowEncodeFpsParked = typeof sdata.followEncodeFpsParked === 'number'
            ? sdata.followEncodeFpsParked : null;
        const server = {
            oemFpsMode: sdata.fpsMode,
            oemFps: typeof sdata.fps === 'number'
                ? Math.max(1, Math.min(60, Math.round(sdata.fps))) : 30,
            oemProximityIdle: !!sdata.proximityIdleThrottle
        };
        const sc = this.savedConfig;
        let pending = false;
        Object.keys(server).forEach(k => {
            const keep = !forceServerMode && !!sc && this._oemFpsLoaded && this.config[k] !== sc[k];
            if (sc) sc[k] = server[k];
            if (keep) pending = true;
            else this.config[k] = server[k];
        });
        this._oemFpsLoaded = true;
        if (pending) this.markChanged();
        this._renderOemFps();
    },

    _renderOemFps() {
        const row = document.getElementById('oemFpsRow');
        const proxRow = document.getElementById('oemProximityIdleRow');
        const show = !!this._oemFpsLoaded && this._oemIdUnset !== true;
        if (row) row.style.display = show ? '' : 'none';
        if (proxRow) proxRow.style.display = show && this.config.oemRecordingMode === 'smart' ? '' : 'none';
        const val = this.config.oemFpsMode === 'follow' ? 'follow' : String(this.config.oemFps);
        document.querySelectorAll('#oemFpsBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === val));
        const slider = document.getElementById('oemFpsSlider');
        if (slider) slider.value = String(this.config.oemFps);
        const value = document.getElementById('oemFpsValue');
        if (value) value.textContent = this.formatFps(this.config.oemFps);
        const note = document.getElementById('oemFpsFollowNote');
        if (note) {
            const n = this._oemFollowEncodeFps;
            const p = this._oemFollowEncodeFpsParked;
            const following = this.config.oemFpsMode === 'follow' && n > 0;
            note.style.display = following ? '' : 'none';
            if (following) {
                const split = p && p !== n;
                const key = split ? 'oem_dashcam.fps_follow_note_split' : 'oem_dashcam.fps_follow_note';
                let t = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key, { n: n, p: p }) : null;
                if (!t || t === key) {
                    t = 'Follow recording frame rate (currently ' + n + ' fps'
                        + (split ? ' driving, ' + p + ' fps parked' : '') + ')';
                }
                note.textContent = t;
            }
        }
        const cb = document.getElementById('oemProximityIdle');
        if (cb) cb.checked = !!this.config.oemProximityIdle;
    },

    setOemFps(v) {
        if (!this._oemFpsLoaded) return;
        if (v === 'follow') {
            this.config.oemFpsMode = 'follow';
        } else {
            const f = parseInt(v, 10);
            if (!Number.isFinite(f) || f < 1 || f > 60) return;
            this.config.oemFpsMode = 'fixed';
            this.config.oemFps = f;
        }
        this._renderOemFps();
        this.markChanged();
    },

    setOemProximityIdle(on) {
        if (!this._oemFpsLoaded) return;
        this.config.oemProximityIdle = !!on;
        this._renderOemFps();
        this.markChanged();
    },

    // ==================== Recording Layout ====================
    //
    // Standard = 2x2 360 mosaic (default). Dashcam = forward road view on
    // top with the 360 left/rear/right cameras tiled along the bottom.
    // Recordings only; telemetry overlay is preserved in both layouts.

    async loadRecordingLayout() {
        if (this._layoutWritePending) return;
        const writeVersion = this._layoutWriteVersion;
        try {
            const resp = await fetch('/api/settings/recording-layout');
            const data = await resp.json();
            if (data.success
                    && !this._layoutWritePending
                    && writeVersion === this._layoutWriteVersion) {
                this._recordingLayout = data.layout || 'standard';
                this._dashcamUseWindshield = !!data.dashcamUseWindshield;
                this._windshieldAvailable = !!data.windshieldAvailable;
                this._applyRecordingLayoutButtons(this._recordingLayout);

                const wsToggle = document.getElementById('dashcamUseWindshield');
                if (wsToggle) {
                    wsToggle.checked = this._dashcamUseWindshield;
                    wsToggle.disabled = !this._windshieldAvailable;
                }

                const infoLine = document.getElementById('windshieldCameraInfo');
                if (infoLine) {
                    if (!this._windshieldAvailable) {
                        infoLine.textContent = BYD.i18n.t('recording.layout_windshield_unavailable');
                        infoLine.style.display = 'block';
                    } else {
                        infoLine.style.display = 'none';
                    }
                }

                this._updateWindshieldToggleVisibility(this._recordingLayout);
            }
        } catch (e) {
            console.warn('Failed to load recording layout:', e);
        }
    },

    _updateWindshieldToggleVisibility(layout) {
        const subSetting = document.getElementById('dashcamWindshieldRow');
        if (subSetting) {
            subSetting.style.display = layout === 'dashcam' ? 'flex' : 'none';
        }
        // The grid + OEM dashcam gives the same view at playback for far less CPU.
        const hint = document.getElementById('dashcamLayoutHint');
        if (hint) hint.style.display = layout === 'dashcam' ? '' : 'none';
    },

    _applyRecordingLayoutButtons(layout) {
        const group = document.getElementById('recLayoutBtns');
        if (!group) return;
        group.querySelectorAll('.btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === layout));
    },

    async setRecordingLayout(layout) {
        if (!this._hydrated || this._layoutWritePending) return;
        this._applyRecordingLayoutButtons(layout);
        this._updateWindshieldToggleVisibility(layout);
        await this._saveRecordingLayout();
    },

    async toggleDashcamWindshield() {
        if (!this._hydrated || this._layoutWritePending) return;
        await this._saveRecordingLayout();
    },

    async _saveRecordingLayout() {
        const group = document.getElementById('recLayoutBtns');
        const active = group ? group.querySelector('.btn-toggle.active') : null;
        const layout = active ? active.dataset.value : 'standard';

        const wsToggle = document.getElementById('dashcamUseWindshield');
        const dashcamUseWindshield = wsToggle ? wsToggle.checked : false;

        this._layoutWriteVersion++;
        this._layoutWritePending = true;
        if (group) {
            group.querySelectorAll('.btn-toggle').forEach(btn => { btn.disabled = true; });
        }
        if (wsToggle) wsToggle.disabled = true;
        try {
            const data = await this._postJson('/api/settings/recording-layout', {
                layout,
                dashcamUseWindshield
            });
            if (data) {
                this._recordingLayout = data.layout || 'standard';
                this._dashcamUseWindshield = !!data.dashcamUseWindshield;
                this._windshieldAvailable = !!data.windshieldAvailable;
                this._applyRecordingLayoutButtons(this._recordingLayout);
                this._updateWindshieldToggleVisibility(this._recordingLayout);

                if (wsToggle) {
                    wsToggle.checked = this._dashcamUseWindshield;
                }

                if (BYD.utils && BYD.utils.toast) {
                    const key = this._recordingLayout === 'dashcam'
                        ? 'recording.layout_dashcam_toast'
                        : 'recording.layout_standard_toast';
                    BYD.utils.toast(BYD.i18n.t(key), 'success');
                }
            } else {
                this._applyRecordingLayoutButtons(this._recordingLayout);
                this._updateWindshieldToggleVisibility(this._recordingLayout);
                if (wsToggle) wsToggle.checked = this._dashcamUseWindshield;
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(BYD.i18n.t('recording.layout_update_failed'), 'error');
                }
            }
        } finally {
            this._layoutWritePending = false;
            if (group) {
                group.querySelectorAll('.btn-toggle').forEach(btn => { btn.disabled = false; });
            }
            if (wsToggle) wsToggle.disabled = !this._windshieldAvailable;
        }
    },

    /**
     * Drive the "Recording Status" card (badge + Current State row) from the
     * live daemon /status payload. core.js calls this on every status poll.
     *
     * Before this hook the card was hard-bound to the static "IDLE"/"Idle"
     * markup in recording.html and never updated by any JS, so it read
     * "not recording" permanently even while a clip was being written. We
     * read the same recordingStatus.{isRecording,modeActive,pipelineRunning}
     * fields the native status pill consumes — isRecording is the raw
     * recorder boolean (momentarily false during the deferred-record window
     * at cold start / ACC-on), and modeActive stays true across it, so we
     * treat (isRecording || (modeActive && pipelineRunning)) as "recording"
     * for the continuous-style modes. PROXIMITY_GUARD's not-recording state
     * is the normal armed/idle state, so it shows "Armed" rather than a
     * false "not recording".
     */
    updateFromStatus(status) {
        var badge = document.getElementById('recStatusBadge');
        var state = document.getElementById('recState');
        if (!badge && !state) return;

        var rec = status && status.recordingStatus;
        // No recordingStatus in the payload (old daemon / daemon not yet up):
        // leave the card on its last-known text rather than blanking it.
        if (!rec) return;

        var mode = rec.configuredMode || 'NONE';
        var isRecording = !!rec.isRecording;
        // Default the compound fields to isRecording so an older daemon that
        // only emits isRecording behaves exactly as the bare flag.
        var modeActive = (typeof rec.modeActive === 'boolean') ? rec.modeActive : isRecording;
        var pipelineRunning = (typeof rec.pipelineRunning === 'boolean') ? rec.pipelineRunning : isRecording;
        // wedged: modeActive is true but the encoder is structurally stuck —
        // nothing is being written. Defaults false (healthy / older daemon).
        var wedged = (rec.wedged === true);
        var gear = rec.gear || 'P';
        var accOn = (rec.accOn === true);
        var isProximity = (mode === 'PROXIMITY_GUARD');
        var off = (mode === 'NONE' || mode === 'UNKNOWN');

        // Mirror the native status pill (StatusOverlayService.updateUI):
        // the deferred-record window (modeActive && pipelineRunning while
        // isRecording is momentarily false) counts as live, EXCEPT when the
        // daemon reports the activation is wedged — then it must fall through
        // to the fault state instead of a false "recording".
        var deferredActive = !isProximity && modeActive && pipelineRunning && !wedged;
        // FIX (false-GREEN): gate the bare isRecording term on !wedged too. The
        // daemon now reports wedged=true when a muxer is open but no video
        // sample has reached disk for >8s (SD unmount / ENOSPC / write
        // failures); without this the card would show "Recording" over a dead
        // writer. Mirrors StatusOverlayService.updateUI's recordingLive.
        var recordingLive = (isRecording && !wedged) || deferredActive;

        // shouldBeRecording mirrors StatusOverlayService.shouldRecordingBeActive:
        // CONTINUOUS records whenever ACC is on; DRIVE_MODE records in D/S/M/N.
        // R never starts drive recording (#1802), so R without a recording is
        // waiting for the next gear, not a fault. Used only to paint the RED
        // fault state when a continuous-style mode should be writing but isn't.
        var driving = (gear === 'D' || gear === 'S' || gear === 'M' || gear === 'N');
        var shouldBeRecording = accOn && (mode === 'CONTINUOUS'
            || (mode === 'DRIVE_MODE' && driving));

        var cls, badgeKey, stateKey;
        if (off) {
            cls = 'inactive'; badgeKey = 'recording.status_idle'; stateKey = 'common.idle';
        } else if (recordingLive) {
            cls = 'active'; badgeKey = 'recording.status_recording'; stateKey = 'recording.state_recording';
        } else if (isProximity) {
            // Armed, waiting for a radar trigger — not a fault.
            cls = 'inactive'; badgeKey = 'recording.status_armed'; stateKey = 'recording.state_armed';
        } else if (shouldBeRecording) {
            // Continuous/drive mode SHOULD be writing but isn't (wedged encoder
            // or stuck activation). Paint the red fault state — mirrors the
            // native pill's status_danger branch so the secondary web card
            // doesn't silently downgrade a real fault to a benign IDLE.
            cls = 'errored'; badgeKey = 'recording.status_problem'; stateKey = 'recording.state_problem';
        } else {
            // Configured continuous/drive mode but standby (parked / ACC off).
            cls = 'inactive'; badgeKey = 'recording.status_idle'; stateKey = 'common.idle';
        }

        this._live = { mode: mode, cls: cls };
        this.renderSimple();

        // Summary tile: shared off look when no mode is set or on a fault (the fault also turns its chip red).
        var hero = document.getElementById('recHero');
        if (hero) hero.classList.toggle('is-off', off || cls === 'errored');

        if (badge) {
            badge.classList.remove('active', 'inactive', 'errored');
            badge.classList.add(cls);
            // Re-point the data-i18n binding to the live key (rather than
            // stripping it) so a runtime language switch — which re-translates
            // [data-i18n] nodes via hydrate(document) — repaints this badge
            // instantly in the new language instead of freezing it until the
            // next status poll. All keys above are static catalog keys.
            badge.setAttribute('data-i18n', badgeKey);
            badge.textContent = BYD.i18n.t(badgeKey);
        }
        if (state) {
            state.setAttribute('data-i18n', stateKey);
            state.textContent = BYD.i18n.t(stateKey);
        }
    }
};

// Alias for backward compatibility
window.RecSettings = BYD.recording;
