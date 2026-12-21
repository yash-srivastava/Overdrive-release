/**
 * BYD Champ - Surveillance Settings Module
 * SOTA: Uses unified config for cross-UID access (app UI + web UI sync)
 * Storage limits and volume selection live on the Storage page.
 */

window.BYD = window.BYD || {};

BYD.surveillance = {
    config: {
        enabled: false,
        distance: 3,
        sensitivity: 3,
        minObjectSize: 0.08,
        flashImmunity: 2,
        detectPerson: true,
        detectCar: true,
        detectBike: true,
        detectAnimal: false,
        preRecordSeconds: 5,
        postRecordSeconds: 10,
        // ACC-off SURVEILLANCE quality tier — INDEPENDENT of the ACC-on
        // dashcam recordingQuality. This page's picker drives the parked
        // sentry bitrate only. Persisted to recording.surveillanceQuality;
        // the server live-applies it to a running parked recording with no
        // encoder reinit. Seeded from the ACC-on tier server-side so it starts
        // matching the old shared value until the user changes it.
        surveillanceQuality: 'STANDARD',
        // Surveillance camera fps — independent of the ACC-on targetFps.
        // Persisted to camera.surveillanceTargetFps.
        surveillanceCameraFps: 15,
        // Codec is SHARED across both axes (a device-compat choice, not a
        // per-mode quality knob), so it stays on the recordingCodec key.
        recordingCodec: 'H264',
        // Server-supplied for UI (filled by load):
        recordingQualityOptions: {},
        activeRecordingEstimate: null,
        surveillanceStorageType: 'INTERNAL',
        // V2 Motion Detection
        environmentPreset: 'outdoor',
        sensitivityLevel: 3,
        detectionZone: 'normal',
        loiteringTime: 3,
        approachTrigger: 2,
        criticalDwell: 0,
        shadowFilter: 2,
        cameraFront: true,
        cameraRight: true,
        cameraLeft: true,
        cameraRear: true,
        motionHeatmap: false,
        filterDebugLog: false,
        discardEmptyBrightMotionEvents: false,
        discardEmptyMotionAtNight: false,
        motionSalienceEnabled: false,
        // Per-quadrant sensitivity / zone overrides. Keys: Q0=front, Q1=right,
        // Q2=rear, Q3=left. Absent key = inherit global. The "Side-cam Boost"
        // UI writes to Q1 + Q3.
        quadrantOverrides: {},
        // Telegram-specific: send a "Recording in progress…" text ping at
        // recording start. OFF by default so users with both PWA + Telegram
        // see one notification per event (PWA has tag-replace; Telegram does
        // not). Telegram-only users may turn this on for low-latency awareness.
        telegramSendStartPing: false,
        // Per-tier Telegram filter — mirrors the push tier toggles. Defaults
        // match: NOTICE off (background noise), ALERT + CRITICAL on.
        telegramNotices: false,
        telegramAlerts: true,
        telegramCritical: true,
        // ACC-OFF mode: 'smart' (motion + AI events, default) | 'continuous'
        // (plain rolling 4-cam recording, no motion, no AI). Backward-compat:
        // installs that pre-date this key see the smart default.
        accOffMode: 'smart',
        // Arm mode: 'lock' (arm on door-lock, disarm on unlock, 60s fallback when
        // lock state is unreadable, default) | 'power' (arm immediately on
        // power-off, disarm on power-on). Both honor safe locations + schedules.
        armMode: 'lock',
        // Parked impact watch and its independent BYD Cloud action.
        impactDetection: false,
        impactSensitivity: 'medium',
        impactDeterrentAction: 'silent',
        // Operating mode: 'onAndOff' (default, full behaviour — keep-awake + post-OFF
        // surveillance run after the car is off) | 'onOnly' (let the head unit sleep
        // once parked; only-while-driving features run). Backward-compat: installs that
        // pre-date this key see the onAndOff default. Read by every post-OFF daemon gate.
        operatingMode: 'onAndOff',
        // Keep ONLY the USB/data rail powered after ACC OFF (e.g. to charge a phone
        // while parked). Default true (unchanged out-of-box behaviour); turning it
        // off lets just that rail sleep on the next ACC-OFF cycle to save the 12V
        // battery. Does NOT affect the cameras — parked surveillance is unaffected.
        keepUsbPowerOnAccOff: true,
        keepUsbPowerControl: 'vehicle_power',
        // Parked cellular keep-alive. Default false = opt-in; only needed on models
        // whose data module sleeps after ACC OFF. Hydrated from /api/surveillance/config
        // and persisted immediately on toggle (no Apply).
        mobileDataKeepAlive: false,
        // Canonical parked Bluetooth preference, shared across every feature.
        bluetoothKeepAlive: false,
        // DiLink 5 only: opt-in BYD-cloud realtime heartbeat while parked.
        // Capability/readiness arrive with /api/surveillance/config so the
        // row can stay hidden on other generations and disabled until the
        // account is verified.
        di5CloudKeepAlive: false,
        di5CloudKeepAliveConfigured: false,
        di5CloudKeepAlivePollerEnabled: false,
        di5CloudKeepAliveSupported: false,
        di5CloudKeepAliveCloudReady: false,
        // Opt-in DiLink 5 parked keep-alive lease. Master switch
        // only — the levers are config-only diagnostics. Deliberately has NO
        // capability flag: DiLink 5 head units exist with and without the
        // QCarCam camera stack, so the row is never tied to the camera-mode
        // selection (unlike di5CloudKeepAlive above).
        di5ParkedKeepAlive: false,
        // Skip the parked keep-alive holds while parked inside a selected
        // existing safe zone (#1716). Off by default; uses saved Safe Locations.
        di5ParkedKeepAliveSkipSafeZones: false,
        di5ParkedKeepAliveSafeZoneIds: [],
        // BYD100F only (#1911): experimental opt-in for parked Surveillance opening
        // the camera (default off). byd100fParkedSentrySupported comes from the
        // server and is true only on a BYD100F head unit; the row is hidden elsewhere.
        byd100fParkedSentry: false,
        byd100fParkedSentrySupported: false,
        // Startup switches save immediately. The server selects the available rows.
        assistOff: { cpd: false, lda: false, elka: false, dms: false, slw: false, whileDriving: false },
        assistOffAvailable: false,
        // Some cars have dedicated DMS and SLW support alongside parked-only controls.
        assistOffDmsAvailable: false,
        assistOffSlwOnly: false,
        assistOffConfirmModel: false,
        assistOffParked: {},
        // Low-power-while-parked master toggle (mirrors camera.surveillanceIdleThrottle
        // + oemDashcam.idleThrottleWhenParked, which are driven together). Default
        // false = today's behaviour (full idle frame rate). Hydrated from
        // /api/settings/unified on load; persisted immediately on toggle.
        lowPowerWhileParked: false,
        // OEM dashcam surveillance mode mirror — 'off' | 'continuous' | 'smart'.
        // Hydrated by loadOemDashcam() from /api/oem-dashcam/config and
        // pushed back to the same endpoint on Apply (oem-tab branch in
        // applySettings()). Lives on the surveillance config object so the
        // dirty diff has a stable key to compare.
        oemSurveillanceMode: 'off',
        // Lens-dewarp strength (Fitzgibbon division model). 0..100, 0=off.
        // Shared with the recording page through UnifiedConfigManager
        // recording.rectifyStrength. Default 0 here so the dirty-diff
        // baseline is a real number even before loadConfig() fires.
        rectifyStrength: 0,
        // Clip segment length in minutes (2/5/10). SAME shared key as the
        // recording page (recording.segmentDurationMinutes) — one control
        // governs both axes, so changing it here changes it there too.
        segmentDurationMinutes: 2,
        // HV-battery SoC cutoff (%) for parked surveillance. Saved to
        // power.lowSocCutoffPercent (NOT the surveillance section) — that's the
        // key SocCutoffMonitor reads to self-shut-down at/below this level.
        // 0 = Off. Immediate-save on drag end (like screenDeterrentDuration),
        // so it stays OUT of the Apply-button tab field map. Default 10 here so
        // the dirty-diff baseline is a real number before loadConfig() lands.
        lowSocCutoffPercent: 10
    },
    savedConfig: null,
    _hydrated: false,
    _writeQueue: Promise.resolve(),
    _surveillanceTogglePending: false,
    _geocodingWritesPending: 0,
    _geocodingWriteVersion: 0,
    _layoutWritePending: false,
    _layoutWriteVersion: 0,
    _surveillanceLayout: 'standard',
    _surveillanceUseWindshield: false,
    _surveillanceWindshieldAvailable: false,
    // Server state read by reportCustomized; unset until loaded.
    _unified: null,
    _geocodingState: null,
    _oemNativeDvrState: null,
    _layoutLoaded: false,
    _telemetryWritesPending: 0,
    _telemetryWriteVersion: 0,
    _telemetryFieldPostInFlight: 0,
    _immediateWriteVersions: {},
    _di5KeepAliveSafeZones: [],
    _di5KeepAliveSafeZonesReady: false,
    _di5KeepAliveSafeZonesError: '',
    _di5KeepAliveSafeZonesRequest: null,
    _di5KeepAliveSafeZoneWritePending: false,
    _di5KeepAliveStatus: null,
    _di5KeepAliveStatusTimer: null,
    _bluetoothWritePending: false,
    _bluetoothReadPending: null,
    hasUnsavedChanges: false,
    lastConfigTimestamp: 0,  // Track config file timestamp for sync

    _enqueueWrite(task) {
        const run = () => task();
        const next = this._writeQueue.then(run, run);
        this._writeQueue = next.catch(() => {});
        return next;
    },

    /** POST JSON. With no reply at all, rejects with catalog text instead of the WebView's English error. */
    async _postRequest(url, body) {
        try {
            return await fetch(url, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(body || {})
            });
        } catch (e) {
            if (e && e.name === 'AbortError') throw e;
            console.warn('POST ' + url + ' got no reply:', e);
            throw new Error(this._survT('offline.car_unreachable',
                "Can't reach the car. The command may not have been delivered."));
        }
    },

    async _fetchJson(url, body) {
        const resp = await this._postRequest(url, body);
        const data = await this._readJsonReply(resp);
        if (!resp.ok || !data || data.success !== true) {
            throw new Error(data && data.error
                ? data.error
                : this._survT('surveillance.request_rejected', 'Request rejected'));
        }
        return data;
    },

    /** Parsed JSON body, or null when the reply is not JSON (proxy error page, empty or cut-off body). */
    async _readJsonReply(resp) {
        const text = await resp.text();
        try {
            return text ? JSON.parse(text) : null;
        } catch (e) {
            return null;
        }
    },

    /** The car's saved surveillance switch, or null when it can't be read. */
    async _readSurveillanceEnabled() {
        try {
            const resp = await fetch('/api/surveillance/config', { cache: 'no-store' });
            const data = await this._readJsonReply(resp);
            const enabled = data && data.success === true && data.config ? data.config.enabled : null;
            return typeof enabled === 'boolean' ? enabled : null;
        } catch (e) {
            return null;
        }
    },

    _applySurveillanceToggle(enabled, deferred) {
        this.config.enabled = enabled;
        if (this.savedConfig) this.savedConfig.enabled = enabled;
        this.updateUI();
        if (BYD.utils && BYD.utils.toast) {
            // deferred=true → the vehicle is on, so the preference is stored
            // but nothing is armed yet. Say that instead of a bare "enabled".
            const msg = deferred
                ? BYD.i18n.t(enabled ? 'surveillance.enabled_deferred' : 'surveillance.disabled_deferred')
                : BYD.i18n.t(enabled ? 'surveillance.enabled' : 'surveillance.disabled');
            BYD.utils.toast(msg, 'success');
        }
    },

    /** Catalog lookup with an English fallback for when the catalog is not loaded. */
    _survT(key, fallback, vars) {
        const v = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key, vars) : null;
        return (v && v !== key) ? v : fallback;
    },

    /** The reply's own error text, else catalog text; the HTTP status goes to the log only. */
    _replyErrorText(resp, data) {
        if (resp && !resp.ok) console.warn('Surveillance settings save: HTTP ' + resp.status);
        return (data && data.error) ? data.error : this._survT('surveillance.request_rejected', 'Request rejected');
    },

    _writeJson(url, body) {
        return this._enqueueWrite(() => this._fetchJson(url, body));
    },

    async _postJson(url, body) {
        try {
            return await this._writeJson(url, body);
        } catch (e) {
            console.warn('Surveillance settings POST failed (' + url + '):', e);
            return null;
        }
    },

    _nextImmediateWrite(key) {
        const version = (this._immediateWriteVersions[key] || 0) + 1;
        this._immediateWriteVersions[key] = version;
        return version;
    },

    _isLatestImmediateWrite(key, version) {
        return this._immediateWriteVersions[key] === version;
    },

    updateBluetoothKeepAliveUI() {
        const toggle = document.getElementById('survBluetoothKeepAlive');
        if (!toggle) return;
        toggle.checked = this.config.bluetoothKeepAlive === true;
        toggle.disabled = !this._hydrated || this._bluetoothWritePending;
    },

    syncBluetoothKeepAlive(value, readVersion) {
        if (typeof value !== 'boolean' || this._bluetoothWritePending) return;
        if (readVersion !== undefined &&
                readVersion !== (this._immediateWriteVersions.bluetoothKeepAlive || 0)) return;
        // Independent immediate-save preferences may hydrate even when another
        // tab has pending edits. Keep both baselines in sync for this key only.
        this.config.bluetoothKeepAlive = value;
        if (this.savedConfig) this.savedConfig.bluetoothKeepAlive = value;
        this.updateBluetoothKeepAliveUI();
    },

    refreshBluetoothKeepAlive() {
        if (this._bluetoothWritePending) return Promise.resolve();
        if (this._bluetoothReadPending) return this._bluetoothReadPending;
        const version = this._immediateWriteVersions.bluetoothKeepAlive || 0;
        const read = fetch('/api/surveillance/config')
            .then(resp => resp.json())
            .then(data => {
                if (data.success && data.config) {
                    this.syncBluetoothKeepAlive(data.config.bluetoothKeepAlive, version);
                }
            })
            .catch(() => {})
            .then(() => {
                if (this._bluetoothReadPending === read) this._bluetoothReadPending = null;
            });
        this._bluetoothReadPending = read;
        return read;
    },

    distanceMap: {
        1: { size: 0.25 },
        2: { size: 0.18 },
        3: { size: 0.12 },
        4: { size: 0.08 },
        5: { size: 0.05 }
    },
    distanceLabel(v) { return BYD.i18n.t('surveillance.distance.' + v + '_label'); },
    distanceHint(v) { return BYD.i18n.t('surveillance.distance.' + v + '_hint'); },

    // Sensitivity controls motion detection thresholds (requiredBlocks + densityThreshold)
    // Block size is LOCKED at 32 - only density and required count vary
    sensitivityMap: {
        1: { required: 4, density: 48 },
        2: { required: 3, density: 40 },
        3: { required: 2, density: 32 },
        4: { required: 2, density: 16 },
        5: { required: 1, density: 12 }
    },
    sensitivityLabel(v) { return BYD.i18n.t('surveillance.sens.' + v + '_label'); },
    sensitivityHint(v) { return BYD.i18n.t('surveillance.sens.' + v + '_hint'); },

    flashImmunityMap: { 0: 'SENSITIVE', 1: 'NORMAL', 2: 'STRICT', 3: 'MAX' },

    // V2 sensitivity level labels — looked up via BYD.i18n
    v2SensLabel(v) { return BYD.i18n.t('surveillance.v2_sens_label.' + v); },
    v2SensHint(v) { return BYD.i18n.t('surveillance.v2_sens_hint.' + v); },

    // V2 environment presets: { sensitivityLevel, detectionZone, loiteringTime, shadowFilter }
    v2Presets: {
        outdoor:  { sensitivityLevel: 3, detectionZone: 'normal', loiteringTime: 3, shadowFilter: 2 },
        garage:   { sensitivityLevel: 4, detectionZone: 'close',  loiteringTime: 2, shadowFilter: 1 },
        street:   { sensitivityLevel: 3, detectionZone: 'normal', loiteringTime: 5, shadowFilter: 3 }
    },

    /** A first load that failed runs init() again once the car answers. Never after a success:
     *  its clock, poll and listeners would double. */
    _retryInitOnReconnect() {
        if (this._initRetryBound || !(window.BYD && BYD.offline && typeof BYD.offline.onReconnect === 'function')) return;
        this._initRetryBound = true;
        BYD.offline.onReconnect(() => this._retryInit());
    },

    /** While a load is still on its way, its failure retries instead. */
    _retryInit() {
        if (this._hydrated) return;
        if (this._initLoading) { this._reconnectDuringInit = true; return; }
        if (this._initRetrying) return;
        this._initRetrying = true;
        this.init().catch(() => {}).then(() => { this._initRetrying = false; });
    },

    async init() {
        // loadConfig() must land FIRST and alone — every loader below reads or
        // writes this.config, and updateUI() renders from it.
        //
        // The rest are idempotent reads of independent endpoints, so they run
        // in PARALLEL. They used to be seven sequential `await`s, which made
        // first paint wait on 11 serial round-trips (loadConfig is itself a
        // 3-deep chain and loadOemDashcam a 2-deep one). On a head unit where
        // the storage endpoints take a few hundred ms each against a large
        // library, that serialization — not any single slow call — is what made
        // this page take seconds to become usable, with Apply disabled, the OEM
        // picker dimmed and the Detection tab inert the whole time.
        // Same fix recording.js already carries (see its init()): ~11 RTTs → ~3.
        // Before the first read: the car answering again while it's on its way retries a failure at once.
        this._retryInitOnReconnect();
        this._initLoading = true;
        const configLoaded = await this.loadConfig();
        if (!configLoaded) {
            this._initLoading = false;
            if (this._reconnectDuringInit) {
                this._reconnectDuringInit = false;
                setTimeout(() => this._retryInit(), 0);
            }
            throw new Error('Failed to load surveillance configuration');
        }
        await Promise.all([
            this.loadTodayCount(),
            this.loadCameraFps(),
            this.loadGeocoding(),
            // Sentry's own composition layout (independent of the dashcam layout).
            this.loadSurveillanceLayout(),
            // Dedicated OEM Dashcam tab — load the mode picker, telemetry
            // toggle, status badge, and native DVR control on init so the
            // user can land directly on the OEM tab and find populated state.
            this.loadOemDashcam(),
            this.loadOemNativeDvr(),
            // ACC-off surveillance telemetry overlay (own master + field selection).
            this.loadSurvTelemetryOverlay(),
            // Floating status-pill controls are shared with Android Settings → Overlay.
            this.loadStatusOverlaySettings(),
            // Saved Safe Locations + lease status for the keep-alive safe-zone option.
            this.loadDi5KeepAliveSafeZones(),
            this.loadDi5KeepAliveStatus(),
        ]);
        this.savedConfig = JSON.parse(JSON.stringify(this.config));
        this.updateUI();
        this.refreshImpactSensorStatus();
        if (!this._impactStatusTimer) {
            this._impactStatusTimer = setInterval(() => {
                if (document.visibilityState === 'visible') this.refreshImpactSensorStatus();
            }, 5000);
        }
        this._hydrated = true;
        this.setStatusOverlayBusy(false);
        this._initLoading = false;
        this.updateBluetoothKeepAliveUI();
        this.applyDi5ParkedKeepAliveUI();
        this.startClock();
        if (!this._di5KeepAliveStatusTimer) {
            this._di5KeepAliveStatusTimer = setInterval(() => {
                if (document.visibilityState === 'visible'
                        && this.config.di5ParkedKeepAlive === true) {
                    this.loadDi5KeepAliveStatus();
                }
            }, 10000);
        }

        // Telegram pairing state — drives the tier filter availability UI.
        // Re-checked when reloadConfig() fires (visibility change, periodic
        // refresh) so a freshly-paired bot un-greys the toggles live.
        this.refreshTelegramAvailability();
        
        // Load BYD Cloud status
        if (window.BydCloud) {
            BydCloud.loadStatus();
        }
        
        // Auto-start heatmap if enabled in config and video display area exists
        if (this.config.motionHeatmap) {
            this.startHeatmap();
        }
        
        // Reload config when page becomes visible (user switches back to tab)
        document.addEventListener('visibilitychange', () => {
            // reloadConfig protects unsaved edits and refreshes independent controls.
            if (document.visibilityState === 'visible') {
                this.reloadConfig();
                this._refreshStorageType();
            }
            // Stop heatmap polling when page is hidden
            if (document.visibilityState === 'hidden' && this._heatmapInterval) {
                this.stopHeatmap();
                this._heatmapWasRunning = true;
            }
            // Restart heatmap when page becomes visible again
            if (document.visibilityState === 'visible' && this._heatmapWasRunning) {
                this._heatmapWasRunning = false;
                if (this.config.motionHeatmap) {
                    this.startHeatmap();
                }
            }
        });
        window.addEventListener('focus', () => {
            if (document.visibilityState === 'visible') {
                this.reloadConfig();
                this._refreshStorageType();
            }
        });
        window.addEventListener('overdrive:resume', () => this.reloadConfig());

        // Re-evaluate Apply enabled-state + unsaved markers whenever the
        // user swaps bottom tabs — markChanged() reads the active tab id
        // each call, so the visible button reflects only the visible tab.
        // Also re-hydrate the OEM card on tab activation so the picker
        // never lingers in its hard-coded {aria-busy="true"} dim state if
        // init's first loadOemDashcam was superseded mid-flight (token
        // race) or hit a transient daemon-not-ready window. Mirrors what
        // visibilitychange already does — same idempotent reload.
        var self = this;
        // A live Simple/Advanced switch changes which tabs Apply covers, and what the choices say.
        window.addEventListener('od:ui-mode', function () { self.markChanged(); self.renderSimple(); });
        if (BYD.i18n && BYD.i18n.onChange) BYD.i18n.onChange(function () { self.renderSimple(); });
        document.addEventListener('ot-tabs:active-changed', function (ev) {
            self.markChanged();
            try {
                if (ev && ev.detail && ev.detail.id === 'oem') {
                    self.loadOemDashcam();
                    self.loadOemNativeDvr();
                }
            } catch (_) {}
        });
    },
    
    async reloadConfig() {
        // Don't reload if user has unsaved changes
        if (this.hasUnsavedChanges) {
            // These controls are independent of the Apply-based surveillance form.
            await this.loadStatusOverlaySettings();
            // Read the shared Bluetooth key without replacing unrelated edits.
            await this.refreshBluetoothKeepAlive();
            return;
        }

        try {
            const bluetoothVersion = this._immediateWriteVersions.bluetoothKeepAlive || 0;
            const resp = await fetch('/api/surveillance/config');
            const data = await resp.json();
            if (data.success && data.config) {
                this.syncBluetoothKeepAlive(data.config.bluetoothKeepAlive, bluetoothVersion);
                // Check if config actually changed (via timestamp)
                const newTimestamp = data.config.lastModified || 0;
                if (newTimestamp > this.lastConfigTimestamp) {
                    // Refresh the storage type needed by the USB-power confirmation.
                    await this.loadStorageType();

                    // Re-check hasUnsavedChanges: reloadConfig() is async with
                    // awaits above. The entry guard only covers entry — if the
                    // user started editing (markChanged) while we were suspended
                    // at an await, we must NOT wholesale-replace this.config with
                    // server data, advance the timestamp, re-baseline savedConfig,
                    // or call updateUI() — doing so would strand config/UI/
                    // savedConfig out of sync and silently discard the pending
                    // edit. Return WITHOUT advancing lastConfigTimestamp so the
                    // next reload re-attempts once the edit is saved. Mirrors the
                    // mid-flight guard in recording.js reloadConfig.
                    if (this.hasUnsavedChanges || this._bluetoothWritePending ||
                            bluetoothVersion !== (this._immediateWriteVersions.bluetoothKeepAlive || 0)) return;

                    // Apply server config atomically (no await between here and
                    // updateUI, so the three stay consistent).
                    const bluetoothCurrent = this.config.bluetoothKeepAlive === true;
                    this.config = Object.assign({}, this.config, data.config, { bluetoothKeepAlive: bluetoothCurrent });
                    // Use server-provided distance/sensitivity if available
                    if (!data.config.distance) {
                        this.config.distance = this.sizeToDistance(this.config.minObjectSize || 0.08);
                    }
                    if (!data.config.sensitivity) {
                        this.config.sensitivity = 3;  // Default
                    }
                    this.lastConfigTimestamp = newTimestamp;
                    this.refetchQualityOptions();

                    this.savedConfig = JSON.parse(JSON.stringify(this.config));
                    this.updateUI();
                }
            }
        } catch (e) {
            console.warn('Failed to reload config:', e);
        }
        // Re-probe Telegram pairing on every reload — newly-paired bots
        // should un-grey the tier toggles without a page refresh.
        this.refreshTelegramAvailability();
        // Re-hydrate the OEM Dashcam tab. The user may have picked a
        // camera id via the Android camera-mapping dialog while this
        // page was hidden; reloadConfig fires on visibilitychange so
        // the cards re-evaluate without a page reload.
        this.loadOemDashcam();
        this.loadOemNativeDvr();
        this.loadDi5KeepAliveSafeZones();
        this.loadDi5KeepAliveStatus();
        // Re-read sentry's layout so a change made elsewhere (or on another
        // device) reflects without a full page reload.
        this.loadSurveillanceLayout();
        // Lens-dewarp slider lives in unified-config recording.* (shared
        // with the dashcam page). /api/surveillance/config doesn't surface
        // it, so re-read it here so a change made on the recording page
        // reflects without a full reload.
        try {
            const uResp = await fetch('/api/settings/unified');
            const uData = await uResp.json();
            if (uData.success && uData.config) this._unified = uData.config;
            // Guard on !hasUnsavedChanges for the same reason as the clip-duration
            // block below: this runs after awaits, so a mid-flight edit to the
            // rectify slider would otherwise be overwritten and savedConfig
            // re-baselined, erasing the dirty diff and graying out Apply.
            if (!this.hasUnsavedChanges &&
                uData.success && uData.config && uData.config.recording &&
                typeof uData.config.recording.rectifyStrength === 'number') {
                var rsRefresh = uData.config.recording.rectifyStrength;
                if (rsRefresh < 0) rsRefresh = 0;
                if (rsRefresh > 100) rsRefresh = 100;
                if (rsRefresh !== this.config.rectifyStrength) {
                    this.config.rectifyStrength = rsRefresh;
                    if (this.savedConfig) this.savedConfig.rectifyStrength = rsRefresh;
                    var slider = document.getElementById('survRectifySlider');
                    var label  = document.getElementById('survRectifyValue');
                    if (slider) slider.value = rsRefresh;
                    if (label) {
                        var offTxt = (BYD.i18n && typeof BYD.i18n.t === 'function')
                            ? BYD.i18n.t('recording.rectify_off') : null;
                        if (!offTxt || offTxt === 'recording.rectify_off') offTxt = 'Off';
                        label.textContent = (rsRefresh === 0) ? offTxt : (rsRefresh + '%');
                    }
                }
            }
            // Shared clip duration — re-sync if the recording page changed it.
            // SIBLING of the rectify block above (NOT nested): segmentDuration
            // must re-sync even when rectifyStrength is absent from the unified
            // config (e.g. a config that only has the segmentDuration default).
            // Mirrors recording.js reloadConfig, where these are sibling ifs.
            // Guard on !hasUnsavedChanges: this runs after the awaits above, so
            // the user may have clicked a clip-duration button mid-flight —
            // without the re-check the resume would overwrite their pending pick
            // AND re-baseline savedConfig, erasing the dirty diff / graying out
            // Apply.
            if (!this.hasUnsavedChanges &&
                uData.success && uData.config && uData.config.recording &&
                typeof uData.config.recording.segmentDurationMinutes === 'number') {
                var sdRefresh = uData.config.recording.segmentDurationMinutes;
                if (sdRefresh !== 2 && sdRefresh !== 5 && sdRefresh !== 10) sdRefresh = 2;
                if (sdRefresh !== this.config.segmentDurationMinutes) {
                    this.config.segmentDurationMinutes = sdRefresh;
                    if (this.savedConfig) this.savedConfig.segmentDurationMinutes = sdRefresh;
                    document.querySelectorAll('#survClipDurationBtns .btn-toggle').forEach(function (btn) {
                        btn.classList.toggle('active', btn.dataset.value === String(sdRefresh));
                    });
                }
            }
            // ACC-off surveillance tier — SIBLING re-sync so a change made on
            // another device / tab reflects on visibility refresh (the surv page
            // now owns recording.surveillanceQuality; /api/surveillance/config
            // does NOT surface it, so re-read it from unified config here — same
            // pattern as the rectify + clip-duration blocks above). Falls back to
            // the ACC-on recordingQuality when the surveillance key is absent, so
            // a pre-split config shows the seeded value. Guarded on
            // !hasUnsavedChanges to protect a mid-flight tier pick.
            if (!this.hasUnsavedChanges &&
                uData.success && uData.config && uData.config.recording) {
                var sqRefresh = uData.config.recording.surveillanceQuality
                    || uData.config.recording.recordingQuality;
                if (sqRefresh && sqRefresh !== this.config.surveillanceQuality) {
                    this.config.surveillanceQuality = sqRefresh;
                    if (this.savedConfig) this.savedConfig.surveillanceQuality = sqRefresh;
                    document.querySelectorAll('#survQualityBtns .btn-toggle').forEach(function (btn) {
                        btn.classList.toggle('active', btn.dataset.value === sqRefresh);
                    });
                    this.renderActiveEstimate();
                }
            }
            // ACC-off surveillance fps — SIBLING re-sync (camera.surveillanceTargetFps),
            // falling back to camera.targetFps when unset. Same guard/pattern.
            if (!this.hasUnsavedChanges &&
                uData.success && uData.config && uData.config.camera) {
                var sfRefresh = (typeof uData.config.camera.surveillanceTargetFps === 'number')
                    ? uData.config.camera.surveillanceTargetFps
                    : uData.config.camera.targetFps;
                if (typeof sfRefresh === 'number' && sfRefresh !== this.config.surveillanceCameraFps) {
                    this.config.surveillanceCameraFps = sfRefresh;
                    if (this.savedConfig) this.savedConfig.surveillanceCameraFps = sfRefresh;
                    document.querySelectorAll('#survFpsBtns .btn-toggle').forEach(function (btn) {
                        btn.classList.toggle('active', btn.dataset.value === String(sfRefresh));
                    });
                    this.renderActiveEstimate();
                }
            }
        } catch (_) {}
        this.reportCustomized();
        await this.loadStatusOverlaySettings();
    },

    async loadStorageType() {
        try {
            const resp = await fetch('/api/settings/storage');
            const data = await resp.json();
            if (data.success && !this.hasUnsavedChanges) {
                this.config.surveillanceStorageType = data.surveillanceStorageType || 'INTERNAL';
                this.renderSimple();
            }
        } catch (e) {
            console.warn('Failed to load surveillance storage type:', e);
        }
    },

    /**
     * The storage type is edited on storage.html now. Re-read it when this page
     * comes back so the keep-USB prompt (toggleKeepUsbPower) sees the current pick.
     */
    _refreshStorageType() {
        const now = Date.now();
        if (now - (this._storageTypeReadAt || 0) < 2000) return;
        this._storageTypeReadAt = now;
        this.loadStorageType();
    },

    // The Storage page owns capacity and usage; only the sentry count is displayed here.
    async loadTodayCount() {
        try {
            const resp = await fetch('/api/recordings/stats');
            const data = await resp.json();
            const today = document.getElementById('eventsToday');
            if (data.indexUnavailable) {
                this._indexDown = true;
                this._todayCount = null;
                this.renderSimple();
                if (today) today.textContent = '--';
                return;
            }
            this._indexDown = false;
            if (data.success) {
                const count = data.byType ? (data.byType.sentry || {}).todayCount : data.sentryTodayCount;
                this._todayCount = parseInt(count, 10) || 0;
                this.renderSimple();
                if (today) {
                    // Keep the arrow separate for RTL mirroring.
                    today.innerHTML = this._todayCount
                        + ' <span class="rtl-flip-arrow" aria-hidden="true">\u2192</span>';
                }

                // Keep one warming retry chain so the count catches up with the index.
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
            console.warn('Failed to load surveillance event count:', e);
        }
    },

    async loadCameraFps() {
        try {
            const resp = await fetch('/api/settings/quality');
            const data = await resp.json();
            if (data.success) {
                this.renderCodecAvailability(data.codecAvailability, data.recordingCodecRuntime);
                // Surveillance-specific fps + tier (fall back to the shared
                // ACC-on value the server sends when the surveillance key is
                // unset, so a fresh install shows the seeded default).
                this.config.surveillanceCameraFps =
                    data.surveillanceCameraFps || data.cameraFps || 15;
                this.config.cameraFpsActual = data.cameraFpsActual || null;
                this.config.cameraFpsClampNote = data.cameraFpsClampNote || null;
                this.config.cameraFpsRequested = data.cameraFpsRequested || null;
                // Pull tier + render data so the picker can show live
                // size estimates without waiting for the next reload.
                if (data.surveillanceQuality) {
                    this.config.surveillanceQuality = data.surveillanceQuality;
                } else if (data.recordingQuality) {
                    this.config.surveillanceQuality = data.recordingQuality;
                }
                // Parked table is computed at the surveillance fps (bitrate scales with fps).
                this.config.recordingQualityOptions =
                    data.surveillanceQualityOptions || data.recordingQualityOptions || {};
                this.config.qualityOptionsByFps = data.qualityOptionsByFps || null;
                this.config.activeRecordingEstimate = data.activeRecordingEstimate || null;
            }
        } catch (e) {
            console.warn('Failed to load camera FPS:', e);
            this.config.surveillanceCameraFps = 15;
        }
    },

    setFps(fps) {
        this.config.surveillanceCameraFps = parseInt(fps, 10);
        document.querySelectorAll('#survFpsBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === String(fps)));
        // FPS shifts the per-tier qualityEquivalent labels — re-render so
        // the user sees the change before pressing Apply. Persistence is
        // routed through applySettings() (recording-tab branch below).
        this.renderActiveEstimate();
        this.markChanged();
    },

    /** Pull a fresh /api/settings/quality and update the local tier table +
     *  active-estimate display. Called after a save that affects per-tier
     *  metadata (codec or fps). */
    async refetchQualityOptions() {
        try {
            const r = await fetch('/api/settings/quality');
            if (!r.ok) return;
            const data = await r.json();
            if (data && data.success) this.renderCodecAvailability(data.codecAvailability, data.recordingCodecRuntime);
            const opts = data && (data.surveillanceQualityOptions || data.recordingQualityOptions);
            if (opts) {
                this.config.recordingQualityOptions = opts;
                this.config.qualityOptionsByFps = data.qualityOptionsByFps || null;
                this.renderActiveEstimate();
            }
        } catch (e) { /* best-effort */ }
    },
    
    startClock() {
        const update = () => {
            const el = document.getElementById('currentTime');
            if (el) {
                el.textContent = new Date().toLocaleTimeString(BYD.i18n.getLang(), {
                    hour: '2-digit',
                    minute: '2-digit',
                    hour12: false
                });
            }
        };
        update();
        setInterval(update, 1000);
        
        // Config refresh (every 10s) to catch external changes (Telegram, IPC)
        setInterval(() => {
            // reloadConfig protects unsaved edits and refreshes independent controls.
            this.reloadConfig();
            this.refreshCodecAvailability();
            // Back off to every 3rd tick (10s → 30s) while the recordings
            // index is down, same rationale as recording.js.
            this._statsSkip = (this._statsSkip || 0) + 1;
            if (!this._indexDown || this._statsSkip % 3 === 0) {
                this.loadTodayCount();
            }
        }, 10000);
    },

    async loadConfig() {
        let loaded = false;
        try {
            const resp = await fetch('/api/surveillance/config');
            const data = await resp.json();
            if (data.success && data.config) {
                loaded = true;
                this.config = Object.assign({}, this.config, data.config);
                // Use server-provided distance/sensitivity if available, otherwise calculate from minObjectSize
                if (!data.config.distance) {
                    this.config.distance = this.sizeToDistance(this.config.minObjectSize || 0.08);
                }
                if (!data.config.sensitivity) {
                    this.config.sensitivity = 3;  // Default
                }
                this.lastConfigTimestamp = data.config.lastModified || Date.now();
            }
        } catch (e) {
            console.warn('Failed to load config:', e);
        }

        // Read the storage type for USB-power confirmation alongside unified config.
        const storageTypePromise = this.loadStorageType();

        // Pull rectifyStrength from the unified-config recording section.
        // The surveillance API doesn't surface it (it lives under recording.*
        // since both flows share one slider value), so we read it directly
        // and also use the camera section to gate visibility on dilink4.
        try {
            const uResp = await fetch('/api/settings/unified');
            const uData = await uResp.json();
            if (uData.success && uData.config) {
                this._unified = uData.config;
                if (uData.config.recording &&
                    typeof uData.config.recording.rectifyStrength === 'number') {
                    var rs = uData.config.recording.rectifyStrength;
                    if (rs < 0) rs = 0; if (rs > 100) rs = 100;
                    this.config.rectifyStrength = rs;
                } else {
                    this.config.rectifyStrength = 0;
                }
                // Shared clip duration (same key the recording page writes).
                if (uData.config.recording &&
                    typeof uData.config.recording.segmentDurationMinutes === 'number') {
                    var sd = uData.config.recording.segmentDurationMinutes;
                    if (sd !== 2 && sd !== 5 && sd !== 10) sd = 2;
                    this.config.segmentDurationMinutes = sd;
                } else {
                    this.config.segmentDurationMinutes = 2;
                }
                try {
                    var mode = uData.config.camera && uData.config.camera.cameraMode;
                    var card = document.getElementById('survRectifyCard');
                    if (card) card.style.display = (mode === 'dilink4') ? 'none' : '';
                    this._cameraMode = mode || null;
                    this.applyDi5SentryKeepAliveNotice();
                } catch (_) {}
                // Treat either persisted flag as ON. They are normally kept in
                // lockstep; OR makes a legacy/partial mismatch visible and lets one
                // OFF click heal both sections instead of hiding an active throttle.
                const cameraLowPower = !!(uData.config.camera
                    && uData.config.camera.surveillanceIdleThrottle === true);
                const oemLowPower = !!(uData.config.oemDashcam
                    && uData.config.oemDashcam.idleThrottleWhenParked === true);
                this.config.lowPowerWhileParked = cameraLowPower || oemLowPower;
            }
        } catch (e) {
            console.warn('Failed to load rectifyStrength: ' + (e && e.message));
        }

        await storageTypePromise;
        return loaded;
    },

    sizeToDistance(size) {
        if (size >= 0.22) return 1;
        if (size >= 0.15) return 2;
        if (size >= 0.10) return 3;
        if (size >= 0.06) return 4;
        return 5;
    },

    /**
     * Per-tab dirty diff. The Apply button is enabled only when the
     * CURRENTLY VISIBLE tab has uncommitted edits, and the per-card
     * "● unsaved" markers each reflect their own tab's dirty state.
     * Switching tabs re-runs the diff so the bar reflects what the user
     * is looking at, not the page-wide aggregate.
     */
    _tabDirty: function () {
        if (!this.savedConfig) return {};
        var dirty = {};
        var map = this._tabFieldMap || {};
        var tabIds = Object.keys(map);
        for (var t = 0; t < tabIds.length; t++) {
            var tabId = tabIds[t];
            var fields = map[tabId];
            var d = false;
            for (var i = 0; i < fields.length; i++) {
                var k = fields[i];
                if (k === '_storage_endpoint') continue;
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
        // Aggregate flag — used by reloadConfig() / visibility refresh to
        // decide whether to skip a server pull. True if ANY tab is dirty.
        this.hasUnsavedChanges = false;
        for (var k in dirtyByTab) {
            if (dirtyByTab[k]) { this.hasUnsavedChanges = true; break; }
        }
        this._dirtyByTab = dirtyByTab;

        // Apply button reflects the active tab only; the one-page layout shows every tab, so any of them.
        var btn = document.getElementById('btnApply');
        if (btn) {
            var activeIsDirty = this._flatSimple() ? this.hasUnsavedChanges : !!dirtyByTab[this._activeTabId()];
            btn.disabled = !activeIsDirty;
            btn.classList.toggle('has-changes', activeIsDirty);
        }

        // Each "● unsaved" marker maps 1:1 to a tab — show only when its
        // own tab is dirty so cards on a clean tab don't flash markers
        // because of edits on another tab.
        var markerTabMap = {
            'detectionUnsaved': 'detection',
            'recordingUnsaved': 'recording'
        };
        for (var elId in markerTabMap) {
            var el = document.getElementById(elId);
            if (el) el.classList.toggle('show', !!dirtyByTab[markerTabMap[elId]]);
        }
    },

    // "Custom settings active" (Simple mode, #1944): the hidden settings saved in this page's config, as
    // [key, default, id of an element in its row, rule]; "a.b" reads config.a.b. Kept as JSON so
    // SurveillanceHiddenDefaultsTest can check the defaults against the Java side.
    HIDDEN_DEFAULTS: [
        ["accOffMode", "smart", "accOffModeBtns", "parked"],
        ["mobileDataKeepAlive", false, "survMobileDataKeepAlive", "parked"],
        ["bluetoothKeepAlive", false, "survBluetoothKeepAlive", null],
        ["di5CloudKeepAlive", false, "survDi5CloudKeepAliveRow", "di5Cloud"],
        ["di5ParkedKeepAlive", false, "survDi5ParkedKeepAliveRow", "parked"],
        ["assistOff.cpd", false, "survAssistOffCpdRow", "assistCpd"],
        ["assistOff.lda", false, "survAssistOffLdaRow", "assistLda"],
        ["assistOff.elka", false, "survAssistOffElkaRow", "assistElka"],
        ["assistOff.dms", false, "survAssistOffDmsRow", "assistDms"],
        ["assistOff.dmsMode", "all", "survAssistOffDmsModeRow", "assistDmsMode"],
        ["assistOff.slw", false, "survAssistOffSlwRow", "assistSlw"],
        ["assistOff.chime", false, "survAssistOffChimeRow", "assistChime"],
        ["assistOff.whileDriving", false, "survAssistOffWhileDrivingRow", "assistDriving"],
        ["lowPowerWhileParked", false, "survLowPowerMode", "parked"],
        ["keepUsbPowerOnAccOff", true, "survKeepUsbPower", null],
        ["lowSocCutoffPercent", 10, "lowSocCutoffSlider", "parked"],
        ["environmentPreset", "outdoor", "envPresetBtns", "smart"],
        ["sensitivityLevel", 3, "v2SensitivitySlider", "smart"],
        ["detectionZone", "normal", "detectionZoneBtns", "smart"],
        ["loiteringTime", 3, "loiteringTimeSlider", "smart"],
        ["approachTrigger", 2, "approachTriggerSlider", "smart"],
        ["criticalDwell", 0, "criticalDwellSlider", "smart"],
        ["shadowFilter", 2, "shadowFilterSelect", "smart"],
        ["motionSalienceEnabled", false, "v2MotionSalience", "smart"],
        ["discardEmptyBrightMotionEvents", false, "v2DiscardEmptyMotion", "smart"],
        ["discardEmptyMotionAtNight", false, "discardEmptyMotionNightRow", "night"],
        ["cameraFront", true, "v2CameraFront", "smart"],
        ["cameraRight", true, "v2CameraRight", "smart"],
        ["cameraLeft", true, "v2CameraLeft", "smart"],
        ["cameraRear", true, "v2CameraRear", "smart"],
        ["detectPerson", true, "detectPerson", "smart"],
        ["detectCar", true, "detectCar", "smart"],
        ["detectBike", false, "detectBike", "smart"],
        ["detectAnimal", false, "detectAnimal", "smart"],
        ["motionHeatmap", false, "v2MotionHeatmap", "smart"],
        ["filterDebugLog", false, "v2FilterDebugLog", "smart"],
        ["scheduleEnabled", false, "scheduleEnabled", null],
        ["screenDeterrentEnabled", false, "screenDeterrentEnabled", null],
        ["screenDeterrentDurationSeconds", 8, "screenDeterrentDurationSlider", "screen"],
        ["screenDeterrentMessage", "", "screenDeterrentMessage", "message"],
        ["screenDeterrentTrigger", "any", "screenDeterrentTriggerRow", "screen"],
        ["screenDeterrentZone", "follow", "screenDeterrentZoneRow", "screen"],
        ["screenDeterrentMaxSessionSeconds", 0, "screenDeterrentMaxSessionRow", "screen"],
        ["screenDeterrentCooldownSeconds", 0, "screenDeterrentCooldownRow", "screen"],
        ["deterrentTrigger", "any", "deterrentTriggerRow", "trigger"],
        ["deterrentZone", "follow", "deterrentZoneRow", "deter"],
        ["deterrentScheduleEnabled", false, "deterrentScheduleRow", "deter"],
        ["deterrentScheduleStartMin", 1200, "deterrentScheduleTimesRow", "schedule"],
        ["deterrentScheduleEndMin", 360, "deterrentScheduleTimesRow", "schedule"],
        ["impactDetection", false, "impactDetection", null],
        ["impactSensitivity", "medium", "impactSensitivityRow", "impact"],
        ["impactDeterrentAction", "silent", "impactDeterrentAction", "impact"],
        ["preRecordSeconds", 5, "preRecSlider", null],
        ["postRecordSeconds", 10, "postRecSlider", null],
        ["recordingCodec", "H264", "codecBtns", null],
        ["segmentDurationMinutes", 2, "survClipDurationBtns", null],
        ["rectifyStrength", 0, "survRectifySlider", "rectify"],
        ["oemSurveillanceMode", "off", "oemSurvModeRow", "oem"]
    ],

    // Same, for hidden settings whose value lives outside savedConfig; storeValues() reads them.
    // A "...Custom" key is true when a setting that follows another one by default differs from it.
    HIDDEN_STORE_DEFAULTS: [
        ["sideCamBoost", false, "sideCamBoostEnabled", "smart"],
        ["roiZones", false, "roiEnabled", "smart"],
        ["parkingEnabled", false, "parkingEnabled", null],
        ["parkingSnapshots", true, "parkingSnapshots", "parking"],
        ["parkingNeighbours", true, "parkingNeighbours", "parking"],
        ["parkingSignage", true, "parkingSignage", "parking"],
        ["parkingGeocodingEnabled", false, "parkingGeocodingEnabled", "parking"],
        ["parkingGeocodingOnline", false, "parkingGeocodingOnline", "parkingOnline"],
        ["parkingRetentionDays", 90, "parkingRetentionDays", "parking"],
        ["parkingStorageCapMb", 300, "parkingStorageCapMb", "parking"],
        ["screenDeterrentImage", false, "screenDeterrentUploadBtn", "screen"],
        ["survGeocodingEnabled", false, "survGeocodingEnabled", null],
        ["survGeocodingOnline", false, "survGeocodingOnline", "geocoding"],
        ["geocodingCustomUrl", "", "survGeocodingCustomUrl", "geocoding"],
        ["surveillanceQualityCustom", false, "survQualityBtns", null],
        ["surveillanceCameraFpsCustom", false, "survFpsBtns", null],
        ["surveillanceLayoutCustom", false, "survLayoutBtns", null],
        ["surveillanceUseWindshieldCustom", false, "survUseWindshield", "windshield"],
        ["survTelemetryOverlay", false, "survTelemetryOverlayEnabled", null],
        ["telemetryFieldsCustom", false, "telemetryFieldsSurveillance", "telemetry"],
        ["statusOverlay.cameraVisible", true, "statusOverlayCamera", null],
        ["statusOverlay.replayVisible", true, "statusOverlayReplay", "overlayCamera"],
        ["statusOverlay.tripVisible", true, "statusOverlayTrip", null],
        ["statusOverlay.chipOpacity", 100, "statusOverlayChipOpacity", null],
        ["statusOverlay.iconOpacity", 100, "statusOverlayIconOpacity", null],
        ["statusOverlay.iconSizeDp", 18, "statusOverlayIconSize", null],
        ["nativeDvrDisabled", false, "oemNativeDvrToggleBtn", "nativeDvr"]
    ],

    // {key: value} for HIDDEN_STORE_DEFAULTS. A store not loaded yet adds nothing, so it is not counted.
    storeValues() {
        const v = {}, cfg = this.savedConfig || {}, u = this._unified;
        // Derived as updateV2UI does for the Side-cam Boost toggle.
        const ov = cfg.quadrantOverrides || {}, q1 = ov.Q1 || {}, q3 = ov.Q3 || {};
        v.sideCamBoost = !!(q1.sensitivityLevel || q3.sensitivityLevel || q1.detectionZone || q3.detectionZone);
        v.roiZones = ['Q0', 'Q1', 'Q2', 'Q3'].some(q => cfg['roiEnabled_' + q] === true);
        const ps = window.ParkingSettings || {}, park = ps.config, pgeo = ps.geocoding;
        if (park) {
            v.parkingEnabled = park.enabled;
            v.parkingSnapshots = park.snapshots;
            v.parkingNeighbours = park.neighbours;
            v.parkingSignage = park.signage;
            v.parkingRetentionDays = park.retentionDays;
            v.parkingStorageCapMb = park.storageCapMb;
        }
        // An inherited place-name choice is the sentry or dashcam one, counted where it is set.
        if (pgeo && !pgeo.inherited) {
            v.parkingGeocodingEnabled = pgeo.enabled;
            v.parkingGeocodingOnline = pgeo.allowOnline;
        }
        v.screenDeterrentImage = (this.config || {}).screenDeterrentHasImage === true;
        const geo = this._geocodingState;
        if (geo) {
            v.survGeocodingEnabled = (geo.surveillance || {}).enabled;
            v.survGeocodingOnline = (geo.surveillance || {}).allowOnline;
            v.geocodingCustomUrl = (geo.advanced || {}).customNominatimBase;
        }
        // Until set here these follow the driving settings, as the server resolves them.
        if (u) {
            const rec = u.recording || {}, cam = u.camera || {};
            const tier = q => {
                q = String(q || '').toUpperCase();
                return ['ECONOMY', 'STANDARD', 'HIGH', 'PREMIUM', 'MAX'].indexOf(q) < 0 ? 'STANDARD' : q;
            };
            if (cfg.surveillanceQuality) {
                v.surveillanceQualityCustom = tier(cfg.surveillanceQuality) !== tier(rec.recordingQuality);
            }
            if (cfg.surveillanceCameraFps) {
                v.surveillanceCameraFpsCustom = Number(cfg.surveillanceCameraFps)
                    !== (typeof cam.targetFps === 'number' ? cam.targetFps : 15);
            }
            if (this._layoutLoaded) {
                v.surveillanceLayoutCustom = this._surveillanceLayout !== (rec.recordingLayout || 'standard');
                v.surveillanceUseWindshieldCustom = this._surveillanceUseWindshield !== (rec.dashcamUseWindshield === true);
            }
        }
        const tel = document.getElementById('survTelemetryOverlayEnabled');
        if (tel) v.survTelemetryOverlay = tel.checked;
        const cat = this._telemetryCatalog, sel = (this._telemetryFields || {}).surveillance;
        if (cat && Array.isArray(sel)) {
            const legacy = cat.filter(f => f.legacyDefault).map(f => f.key);
            v.telemetryFieldsCustom = sel.length !== legacy.length || legacy.some(k => sel.indexOf(k) < 0);
        }
        const so = this._statusOverlaySettings;
        if (so) Object.keys(so).forEach(k => { v['statusOverlay.' + k] = so[k]; });
        if (this._oemNativeDvrState) v.nativeDvrDisabled = this._oemNativeDvrState === 'disabled';
        return v;
    },

    // Lists the rows of hidden settings whose saved value is not the default. A rule skips a setting
    // this car does not show, or one whose parent leaves it without effect (e.g. detection in Continuous).
    reportCustomized() {
        const shell = window.OverdriveAppShell, cfg = this.savedConfig, live = this.config || {};
        if (!shell || !shell.setCustomized || !cfg) return;
        const sv = this.storeValues(), dvrCard = document.getElementById('oemNativeDvrCard');
        const assist = live.assistOffAvailable === true;
        const parked = (cfg.operatingMode || 'onAndOff') !== 'onOnly';
        const smart = (cfg.accOffMode || 'smart') !== 'continuous';
        const deter = (cfg.deterrentAction || 'silent') !== 'silent';
        const screen = cfg.screenDeterrentEnabled === true;
        const rules = {
            parked: parked,
            di5Cloud: parked && live.di5CloudKeepAliveSupported === true,
            assistCpd: assist || this._parkedAssist('cpd'),
            assistLda: assist || this._parkedAssist('lda'),
            assistElka: assist || this._parkedAssist('elka'),
            assistDms: assist || live.assistOffDmsAvailable === true,
            assistDmsMode: assist && (cfg.assistOff || {}).dms === true,
            assistSlw: assist || live.assistOffDmsAvailable === true || this._parkedAssist('slw'),
            assistChime: assist,
            assistDriving: assist && ['cpd', 'lda', 'elka', 'dms', 'slw', 'chime'].some(c => (cfg.assistOff || {})[c] === true),
            smart: smart,
            night: smart && cfg.discardEmptyBrightMotionEvents === true,
            screen: screen,
            message: screen && live.screenDeterrentHasImage !== true,
            deter: deter,
            trigger: deter && cfg.deterrentTrigger !== 'person',  // what the Simple card itself picks, and says
            schedule: deter && cfg.deterrentScheduleEnabled === true,
            impact: cfg.impactDetection === true,
            rectify: this._cameraMode !== 'dilink4',
            oem: this._oemIdUnset !== true,
            parking: sv.parkingEnabled === true,
            parkingOnline: sv.parkingEnabled === true && sv.parkingGeocodingEnabled === true,
            geocoding: sv.survGeocodingEnabled === true,
            windshield: this._surveillanceWindshieldAvailable === true && this._surveillanceLayout === 'dashcam',
            telemetry: sv.survTelemetryOverlay === true,
            overlayCamera: sv['statusOverlay.cameraVisible'] === true,
            nativeDvr: !!dvrCard && dvrCard.style.display !== 'none'
        };
        const rows = [];
        const check = (table, value) => table.forEach(d => {
            if (d[3] && !rules[d[3]]) return;
            let v = value(d[0]);
            if (v == null || v === '') v = d[1];  // a missing value is the server's default
            if (typeof d[1] === 'boolean') v = v === true;
            if (String(v).trim() === String(d[1])) return;
            // Object classes are chips under a shared "Detect Objects" row.
            const el = document.getElementById(d[2]), chips = el && el.closest('.checkbox-row');
            const row = chips ? chips.previousElementSibling : el && el.closest('.setting-row, .setting-stack');
            if (row) rows.push(row);
        });
        check(this.HIDDEN_DEFAULTS, k => {
            const path = k.split('.');
            return path[1] ? (cfg[path[0]] || {})[path[1]] : cfg[k];
        });
        check(this.HIDDEN_STORE_DEFAULTS, k => sv[k]);
        shell.setCustomized('surveillance', rows);
    },

    updateUI() {
        // Null-guard every top-level DOM read. updateUI is reused on
        // notifications.html (via initTelegramOnly) which only mounts the
        // Telegram subset of these controls — without the guards, the very
        // first missing element threw and aborted the function before it
        // reached the v2Telegram* checkboxes, leaving the toggles blank
        // after a page reload even when the persisted value was true.
        const survEnabled = document.getElementById('survEnabled');
        if (survEnabled) survEnabled.checked = this.config.enabled;

        const badge = document.getElementById('survStatusBadge');
        if (badge) {
            badge.textContent = this.config.enabled ? BYD.i18n.t('surveillance.badge_on') : BYD.i18n.t('surveillance.badge_off');
            badge.className = 'status-badge ' + (this.config.enabled ? 'active' : 'inactive');
        }

        const preRecSlider = document.getElementById('preRecSlider');
        if (preRecSlider) preRecSlider.value = this.config.preRecordSeconds;
        const preRecValue = document.getElementById('preRecValue');
        if (preRecValue) preRecValue.textContent = this.config.preRecordSeconds + BYD.units.secondSuffix(true);
        const preLabel = document.getElementById('preLabel');
        if (preLabel) preLabel.textContent = BYD.i18n.t('surveillance.before_seconds', {n: this.config.preRecordSeconds});
        const timelinePre = document.getElementById('timelinePre');
        if (timelinePre) timelinePre.style.flex = this.config.preRecordSeconds / 10;

        const postRecSlider = document.getElementById('postRecSlider');
        if (postRecSlider) postRecSlider.value = this.config.postRecordSeconds;
        const postRecValue = document.getElementById('postRecValue');
        if (postRecValue) postRecValue.textContent = this.config.postRecordSeconds + BYD.units.secondSuffix(true);
        const postLabel = document.getElementById('postLabel');
        if (postLabel) postLabel.textContent = BYD.i18n.t('surveillance.after_seconds', {n: this.config.postRecordSeconds});
        const timelinePost = document.getElementById('timelinePost');
        if (timelinePost) timelinePost.style.flex = this.config.postRecordSeconds / 20;

        // Surveillance tier picker — bound to the ACC-off surveillanceQuality
        // key (independent of the dashcam page's recordingQuality picker).
        document.querySelectorAll('#survQualityBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === this.config.surveillanceQuality));
        document.querySelectorAll('#codecBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === this.config.recordingCodec));

        // Surveillance camera FPS buttons — bound to surveillanceCameraFps.
        document.querySelectorAll('#survFpsBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === String(this.config.surveillanceCameraFps || 15)));

        // Clip duration buttons (shared across recording + surveillance).
        document.querySelectorAll('#survClipDurationBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === String(this.config.segmentDurationMinutes || 2)));

        // Lens-dewarp slider (shared across recording + surveillance).
        var rectifySlider = document.getElementById('survRectifySlider');
        var rectifyLabel  = document.getElementById('survRectifyValue');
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

        // Active estimate (per-tier subtitles removed — info is summarised below).
        this.renderActiveEstimate();

        // V2 Motion Detection UI
        this.updateV2UI();

        // Deterrent Action UI
        this.updateDeterrentUI();

        // Reset Apply button state after UI update (no unsaved changes after load)
        this.hasUnsavedChanges = false;
        const btnApply = document.getElementById('btnApply');
        if (btnApply) btnApply.disabled = true;
        var _du = document.getElementById('detectionUnsaved'); if (_du) _du.classList.remove('show');
        var _ru = document.getElementById('recordingUnsaved'); if (_ru) _ru.classList.remove('show');
        this.reportCustomized();
    },

    updateCheckboxStyles() {
        ['detectPerson', 'detectCar', 'detectBike', 'detectAnimal'].forEach(id => {
            const cb = document.getElementById(id);
            if (cb && cb.parentElement) {
                cb.parentElement.classList.toggle('active', cb.checked);
            }
        });
    },

    async toggleSurveillance() {
        const toggle = document.getElementById('survEnabled');
        if (!toggle) return;
        if (!this._hydrated || !this.savedConfig || this._surveillanceTogglePending) {
            toggle.checked = !!this.config.enabled;
            return;
        }
        const enabled = toggle.checked;
        this._surveillanceTogglePending = true;
        toggle.disabled = true;
        try {
            const body = await this._enqueueWrite(async () => {
                let res = null;
                let data = null;
                try {
                    // A sized body keeps tunnels from re-framing an empty POST as chunked.
                    res = await fetch(
                        enabled ? '/api/surveillance/enable' : '/api/surveillance/disable',
                        { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}' });
                    data = await this._readJsonReply(res);
                } catch (network) {
                    data = null;
                }
                if (!data) {
                    // No JSON reply (tunnel error page, dropped connection): the outcome is unknown.
                    const unconfirmed = new Error(BYD.i18n.t('surveillance.toggle_failed')
                        + (res && !res.ok ? ' (HTTP ' + res.status + ')' : ''));
                    unconfirmed.unconfirmed = true;
                    throw unconfirmed;
                }
                if (!res.ok || data.success !== true) {
                    throw new Error(data.error || BYD.i18n.t('surveillance.toggle_failed'));
                }
                return data;
            });
            this._applySurveillanceToggle(enabled, !!(body && body.deferred));
        } catch (e) {
            const actual = e && e.unconfirmed ? await this._readSurveillanceEnabled() : null;
            if (actual === enabled) {
                this._applySurveillanceToggle(enabled, false);
            } else {
                if (actual !== null) {
                    this.config.enabled = actual;
                    if (this.savedConfig) this.savedConfig.enabled = actual;
                }
                toggle.checked = !!this.config.enabled;
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast((e && e.message)
                        || BYD.i18n.t('surveillance.toggle_failed'), 'error');
                }
            }
        } finally {
            this._surveillanceTogglePending = false;
            this.applyOperatingModeUI();
        }
    },

    // Removed: updateDistance / updateSensitivity / updateFlashImmunity — the v1
    // sliders they drove no longer exist on any page (superseded by the v2
    // sensitivity slider and the detection-zone buttons) and nothing called them.
    // Their unguarded getElementById(...).textContent would have thrown.

    updateDetection() {
        this.config.detectPerson = document.getElementById('detectPerson').checked;
        this.config.detectCar = document.getElementById('detectCar').checked;
        this.config.detectBike = document.getElementById('detectBike').checked;
        var _da = document.getElementById('detectAnimal');
        if (_da) this.config.detectAnimal = _da.checked;
        this.updateCheckboxStyles();
        this.markChanged();
    },

    updatePreRec(value) {
        this.config.preRecordSeconds = parseInt(value);
        document.getElementById('preRecValue').textContent = value + BYD.units.secondSuffix(true);
        document.getElementById('preLabel').textContent = BYD.i18n.t('surveillance.before_seconds', {n: value});
        document.getElementById('timelinePre').style.flex = value / 10;
        this.markChanged();
    },

    updatePostRec(value) {
        this.config.postRecordSeconds = parseInt(value);
        document.getElementById('postRecValue').textContent = value + BYD.units.secondSuffix(true);
        document.getElementById('postLabel').textContent = BYD.i18n.t('surveillance.after_seconds', {n: value});
        document.getElementById('timelinePost').style.flex = value / 20;
        this.markChanged();
    },

    /**
     * Lens-dewarp slider (0..100). Mirrors the slider on the recording page
     * — same UnifiedConfigManager key (recording.rectifyStrength), same
     * effect on the active recorder. Editing here also affects ACC-on
     * dashcam recordings (and vice versa).
     *
     * Live debounced POST so the recorder picks up the change as the user
     * drags; Apply persists it durably alongside other recording-tab fields.
     */
    updateRectifyStrength(value) {
        var v = parseInt(value);
        if (isNaN(v)) v = 0;
        if (v < 0) v = 0;
        if (v > 100) v = 100;
        this.config.rectifyStrength = v;
        var label = document.getElementById('survRectifyValue');
        if (label) {
            var offTxt = (BYD.i18n && typeof BYD.i18n.t === 'function')
                ? BYD.i18n.t('recording.rectify_off') : null;
            if (!offTxt || offTxt === 'recording.rectify_off') offTxt = 'Off';
            label.textContent = (v === 0) ? offTxt : (v + '%');
        }
        this.markChanged();
        if (this._rectifyDebounce) clearTimeout(this._rectifyDebounce);
        var self = this;
        this._rectifyDebounce = setTimeout(function () {
            self._postJson('/api/settings/unified', {
                section: 'recording',
                data: { rectifyStrength: v }
            });
        }, 200);
    },

    /** Clip segment length (minutes: 2/5/10). SAME shared key as the recording
     *  page — editing here also changes the dashcam axis. Persisted on Apply
     *  via the quality POST (which validates + live-applies to both axes);
     *  takes effect on the next segment rotation. */
    setClipDuration(minutes) {
        var m = parseInt(minutes, 10);
        if (m !== 2 && m !== 5 && m !== 10) m = 2;
        this.config.segmentDurationMinutes = m;
        document.querySelectorAll('#survClipDurationBtns .btn-toggle').forEach(function (btn) {
            btn.classList.toggle('active', btn.dataset.value === String(m));
        });
        this.markChanged();
    },

    setRecordingQuality(tier) {
        this.config.surveillanceQuality = tier;
        document.querySelectorAll('#survQualityBtns .btn-toggle').forEach(btn =>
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
        this.renderActiveEstimate();
        this.markChanged();
    },

    /** Look up the per-tier estimate computed by the server (codec+fps already
     *  factored in). Returns null if not loaded yet. */
    estimateForTier(tier, fps) {
        const byFps = this.config.qualityOptionsByFps;
        const opts = (byFps && byFps[String(fps)]) || this.config.recordingQualityOptions || {};
        return opts[tier] || null;
    },

    formatEstimate(est) {
        if (!est) return '—';
        const parts = [BYD.i18n.t('recording.unit_mbps', {n: (est.bitrateMbps != null ? est.bitrateMbps : '—')})];
        if (est.mbPer2Min != null) parts.push(BYD.i18n.t('recording.unit_mb_per_2min', {n: est.mbPer2Min}));
        if (est.qualityEquivalent) parts.push(est.qualityEquivalent);
        return parts.join(' · ');
    },

    renderActiveEstimate() {
        const el = document.getElementById('survActiveEstimate');
        if (el) {
            // Compute locally from the user's *current* selection, not the
            // server's stale activeRecordingEstimate. Show "saved → pending"
            // diff when the user has changed the tier without applying yet.
            const currentTier = this.config.surveillanceQuality;
            const savedTier = this.savedConfig ? this.savedConfig.surveillanceQuality : currentTier;
            const currentFps = this.config.surveillanceCameraFps;
            const savedFps = this.savedConfig ? this.savedConfig.surveillanceCameraFps : currentFps;
            const currentEst = this.estimateForTier(currentTier, currentFps);
            const savedEst = this.estimateForTier(savedTier, savedFps);
            if ((currentTier === savedTier && currentFps === savedFps) || !savedEst) {
                el.textContent = this.formatEstimate(currentEst);
            } else {
                el.textContent = this.formatEstimate(savedEst)
                    + BYD.i18n.t('recording.estimate_diff_arrow')
                    + this.formatEstimate(currentEst);
            }
        }
        // Measured-FPS row mirrors recording.html: shown when the HAL is
        // emitting at a different rate than what the user requested.
        const row = document.getElementById('survFpsClampRow');
        const fpsEl = document.getElementById('survFpsActual');
        if (row && fpsEl) {
            const actual = this.config.cameraFpsActual;
            if (actual == null) {
                row.style.display = 'none';
            } else {
                row.style.display = '';
                const requested = this.config.cameraFpsRequested;
                fpsEl.textContent = requested
                    ? this._survT('recording.fps_clamp_note', this.config.cameraFpsClampNote,
                        { actual: Math.round(actual), requested: requested })
                    : this._survT('recording.unit_fps', actual + ' fps', { n: actual });
            }
        }
    },

    // ==================== V2 Motion Detection ====================

    // V2 hint texts — looked up via BYD.i18n
    v2EnvPresetHint(preset) { return BYD.i18n.t('surveillance.env_hint.' + preset); },
    v2DetectionZoneHint(zone) { return BYD.i18n.t('surveillance.zone_hint.' + zone); },

    /**
     * ACC-OFF mode toggle. Persists immediately (no Apply step) because the
     * choice flips a different recording subsystem and waiting until the
     * user re-finds the Apply button on a different tab is awkward. Mirrors
     * the immediate-save pattern used for Telegram tier toggles.
     *
     * Side effect: dim/disable the detection / side-cam / ROI cards when
     * Continuous is selected — those settings are inert in continuous mode
     * (no motion analysis runs), so showing them as live is misleading.
     */
    setAccOffMode(mode) {
        if (mode !== 'smart' && mode !== 'continuous') return;
        const prev = this.config.accOffMode || 'smart';
        if (prev === mode) return;
        const writeVersion = this._nextImmediateWrite('accOffMode');

        this.config.accOffMode = mode;
        // Reflect button state immediately so the click feels responsive
        // before the network round-trip resolves.
        document.querySelectorAll('#accOffModeBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === mode));
        this.applyAccOffModeUI();

        const self = this;
        this._writeJson('/api/surveillance/config', { accOffMode: mode })
          .then(() => {
              if (self.savedConfig) self.savedConfig.accOffMode = mode;
              if (!self._isLatestImmediateWrite('accOffMode', writeVersion)) return;
              self.config.accOffMode = mode;
              document.querySelectorAll('#accOffModeBtns .btn-toggle').forEach(btn =>
                  btn.classList.toggle('active', btn.dataset.value === mode));
              self.applyAccOffModeUI();
              self.markChanged();
              if (BYD.utils && BYD.utils.toast) {
                  const k = mode === 'continuous'
                      ? 'surveillance.accoff_saved_continuous'
                      : 'surveillance.accoff_saved_smart';
                  const fallback = mode === 'continuous'
                      ? 'Continuous recording enabled'
                      : 'Smart event recording enabled';
                  const localized = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(k) : null;
                  BYD.utils.toast(localized || fallback, 'success');
              }
          })
          .catch(() => {
              if (!self._isLatestImmediateWrite('accOffMode', writeVersion)) return;
              // Revert in-memory + UI on failure so the displayed state
              // matches the server.
              const persisted = self.savedConfig && self.savedConfig.accOffMode
                  ? self.savedConfig.accOffMode : prev;
              self.config.accOffMode = persisted;
              document.querySelectorAll('#accOffModeBtns .btn-toggle').forEach(btn =>
                  btn.classList.toggle('active', btn.dataset.value === persisted));
              self.applyAccOffModeUI();
              if (BYD.utils && BYD.utils.toast) {
                  const localized = BYD.i18n && BYD.i18n.t
                      ? BYD.i18n.t('surveillance.accoff_save_failed') : null;
                  BYD.utils.toast(localized || 'Could not save mode', 'error');
              }
          });
    },

    setArmMode(mode) {
        if (mode !== 'lock' && mode !== 'power') return;
        const prev = this.config.armMode || 'lock';
        if (prev === mode) return;
        const writeVersion = this._nextImmediateWrite('armMode');

        this.config.armMode = mode;
        // Reflect button state immediately so the click feels responsive
        // before the network round-trip resolves.
        document.querySelectorAll('#armModeBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === mode));
        this.applyArmModeUI();

        const self = this;
        this._writeJson('/api/surveillance/config', { armMode: mode })
          .then(() => {
              if (self.savedConfig) self.savedConfig.armMode = mode;
              if (!self._isLatestImmediateWrite('armMode', writeVersion)) return;
              self.config.armMode = mode;
              document.querySelectorAll('#armModeBtns .btn-toggle').forEach(btn =>
                  btn.classList.toggle('active', btn.dataset.value === mode));
              self.applyArmModeUI();
              self.markChanged();
              if (BYD.utils && BYD.utils.toast) {
                  const k = mode === 'power'
                      ? 'surveillance.arm_saved_power'
                      : 'surveillance.arm_saved_lock';
                  const fallback = mode === 'power'
                      ? 'Arms on power-off'
                      : 'Arms on door lock';
                  const localized = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(k) : null;
                  BYD.utils.toast(localized || fallback, 'success');
              }
          })
          .catch(() => {
              if (!self._isLatestImmediateWrite('armMode', writeVersion)) return;
              // Revert in-memory + UI on failure so the displayed state
              // matches the server.
              const persisted = self.savedConfig && self.savedConfig.armMode
                  ? self.savedConfig.armMode : prev;
              self.config.armMode = persisted;
              document.querySelectorAll('#armModeBtns .btn-toggle').forEach(btn =>
                  btn.classList.toggle('active', btn.dataset.value === persisted));
              self.applyArmModeUI();
              if (BYD.utils && BYD.utils.toast) {
                  const localized = BYD.i18n && BYD.i18n.t
                      ? BYD.i18n.t('surveillance.arm_save_failed') : null;
                  BYD.utils.toast(localized || 'Could not save arm mode', 'error');
              }
          });
    },

    /**
     * Update the arm-mode hint paragraph based on the current armMode.
     * Called from setArmMode() and the load path (updateV2UI). Cosmetic only.
     */
    applyArmModeUI() {
        const mode = this.config.armMode || 'lock';
        const hintKey = mode === 'power'
            ? 'surveillance.arm_hint_power'
            : 'surveillance.arm_hint_lock';
        const hintEl = document.getElementById('armModeHint');
        if (hintEl) {
            hintEl.setAttribute('data-i18n', hintKey);
            hintEl.textContent = (BYD.i18n && BYD.i18n.t)
                ? (BYD.i18n.t(hintKey) || hintEl.textContent)
                : hintEl.textContent;
        }
    },

    /**
     * Operating mode: 'onAndOff' (full behaviour) | 'onOnly' (let the head unit sleep
     * after the car is off). Optimistic set → POST /api/surveillance/config → revert +
     * toast on failure. Mirrors setArmMode(). Takes effect on the next ACC cycle (the
     * daemons re-read the mtime-gated config); no live restart, matching arm mode.
     */
    setOperatingMode(mode) {
        if (mode !== 'onAndOff' && mode !== 'onOnly') return;
        const prev = this.config.operatingMode || 'onAndOff';
        if (prev === mode) return;
        const writeVersion = this._nextImmediateWrite('operatingMode');

        this.config.operatingMode = mode;
        document.querySelectorAll('#operatingModeBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === mode));
        this.applyOperatingModeUI();

        const self = this;
        this._writeJson('/api/surveillance/config', { operatingMode: mode })
          .then(() => {
              if (self.savedConfig) self.savedConfig.operatingMode = mode;
              if (!self._isLatestImmediateWrite('operatingMode', writeVersion)) return;
              self.config.operatingMode = mode;
              document.querySelectorAll('#operatingModeBtns .btn-toggle').forEach(btn =>
                  btn.classList.toggle('active', btn.dataset.value === mode));
              self.applyOperatingModeUI();
              self.markChanged();
              if (BYD.utils && BYD.utils.toast) {
                  const k = mode === 'onOnly'
                      ? 'surveillance.operating_mode_saved_on_only'
                      : 'surveillance.operating_mode_saved_on_off';
                  const fallback = mode === 'onOnly'
                      ? 'Sleeps when the car is off'
                      : 'Keeps working while parked';
                  const localized = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(k) : null;
                  BYD.utils.toast(localized || fallback, 'success');
              }
          })
          .catch(() => {
              if (!self._isLatestImmediateWrite('operatingMode', writeVersion)) return;
              const persisted = self.savedConfig && self.savedConfig.operatingMode
                  ? self.savedConfig.operatingMode : prev;
              self.config.operatingMode = persisted;
              document.querySelectorAll('#operatingModeBtns .btn-toggle').forEach(btn =>
                  btn.classList.toggle('active', btn.dataset.value === persisted));
              self.applyOperatingModeUI();
              if (BYD.utils && BYD.utils.toast) {
                  const localized = BYD.i18n && BYD.i18n.t
                      ? BYD.i18n.t('surveillance.operating_mode_save_failed') : null;
                  BYD.utils.toast(localized || 'Could not save operating mode', 'error');
              }
          });
    },

    /**
     * Update the operating-mode hint paragraph based on the current operatingMode.
     * Called from setOperatingMode() and the load path (updateV2UI). Cosmetic only.
     */
    applyOperatingModeUI() {
        const mode = this.config.operatingMode || 'onAndOff';
        const inert = (mode === 'onOnly');
        const hintKey = inert
            ? 'surveillance.operating_mode_hint_on_only'
            : 'surveillance.operating_mode_hint_on_off';
        const hintEl = document.getElementById('operatingModeHint');
        if (hintEl) {
            hintEl.setAttribute('data-i18n', hintKey);
            hintEl.textContent = (BYD.i18n && BYD.i18n.t)
                ? (BYD.i18n.t(hintKey) || hintEl.textContent)
                : hintEl.textContent;
        }

        // Inert-state reflection: in "On Only" mode Overdrive fully shuts down when
        // parked, so every post-vehicle-OFF surveillance control is meaningless. Dim +
        // disable them (and their hints) so the user isn't tuning knobs that can't apply,
        // and show one explanatory note. Mirrors applyAccOffModeUI's dim idiom
        // (opacity + pointer-events, Chrome-58/ES5-safe). We DO NOT dim the operating-mode
        // row itself (or the user couldn't switch back). Restored (inert=false) on onAndOff.
        const self = this;
        const dimRow = function (controlId) {
            const el = document.getElementById(controlId);
            if (!el) return;
            const row = el.closest ? el.closest('.setting-row') : null;
            if (row) {
                row.style.opacity = inert ? '0.45' : '';
                row.style.pointerEvents = inert ? 'none' : '';
            }
        };
        const dimHint = function (hintId) {
            const h = document.getElementById(hintId);
            if (h) { h.style.opacity = inert ? '0.45' : ''; }
        };
        // Post-OFF surveillance controls (all inert when onOnly).
        ['survEnabled', 'survKeepUsbPower', 'survMobileDataKeepAlive', 'survDi5CloudKeepAlive', 'survDi5ParkedKeepAlive', 'survDi5ParkedKeepAliveSkipSafeZones', 'survDi5KeepAliveSafeZoneList', 'survByd100fParkedSentry', 'survLowPowerMode', 'lowSocCutoffSlider']
            .forEach(dimRow);
        dimHint('lowSocCutoffHint');
        // Arm-mode + ACC-off-mode are btn-groups (no single input id) — dim by their
        // container's row + hint, and disable the buttons so it's not merely visual.
        ['armModeBtns', 'accOffModeBtns'].forEach(function (grpId) {
            const grp = document.getElementById(grpId);
            if (grp) {
                const row = grp.closest ? grp.closest('.setting-row') : null;
                if (row) {
                    row.style.opacity = inert ? '0.45' : '';
                    row.style.pointerEvents = inert ? 'none' : '';
                }
                const btns = grp.querySelectorAll('.btn-toggle');
                for (let i = 0; i < btns.length; i++) btns[i].disabled = inert;
            }
        });
        dimHint('armModeHint');
        dimHint('accOffModeHint');
        // Disable the underlying inputs too (defensive — not touch-only).
        ['survEnabled', 'survKeepUsbPower', 'survMobileDataKeepAlive', 'survDi5CloudKeepAlive', 'survDi5ParkedKeepAlive', 'survDi5ParkedKeepAliveSkipSafeZones', 'survByd100fParkedSentry', 'survLowPowerMode', 'lowSocCutoffSlider']
            .forEach(function (id) {
                const el = document.getElementById(id);
                if (el) el.disabled = inert
                    || (id === 'survEnabled' && self._surveillanceTogglePending);
            });
        this.applyDi5CloudKeepAliveUI();
        this.applyDi5ParkedKeepAliveUI();
        this.applyByd100fParkedSentryUI();
        // Explanatory note (shown only when inert).
        const note = document.getElementById('postOffDisabledNotice');
        if (note) note.style.display = inert ? '' : 'none';
        this.renderSimple();
    },

    /**
     * Update the hint paragraph + dim/restore detection-related cards based
     * on the current accOffMode. Called from setAccOffMode() and from the
     * load path (updateV2UI). No save side-effect — purely cosmetic.
     */
    applyAccOffModeUI() {
        const mode = this.config.accOffMode || 'smart';
        const hintKey = mode === 'continuous'
            ? 'surveillance.accoff_hint_continuous'
            : 'surveillance.accoff_hint_smart';
        const hintEl = document.getElementById('accOffModeHint');
        if (hintEl) {
            hintEl.setAttribute('data-i18n', hintKey);
            hintEl.textContent = (BYD.i18n && BYD.i18n.t)
                ? (BYD.i18n.t(hintKey) || hintEl.textContent)
                : hintEl.textContent;
        }
        // Dim the cards whose contents don't apply in continuous mode:
        // motion/AI detection cards (sensitivity, env preset, side-cam
        // boost, ROI) all live on data-tab="detection". We deliberately
        // don't dim the Recording tab — codec / bitrate / fps still apply
        // for continuous output. Safe Locations also stays live (the
        // gating still works) and we skip the mode-toggle card itself.
        const dim = (mode === 'continuous');
        document.querySelectorAll('.card[data-tab="detection"]').forEach(card => {
            if (card.querySelector('#safeLocEnabled')) return;
            if (card.querySelector('#accOffModeBtns')) return;
            card.style.opacity = dim ? '0.45' : '';
            card.style.pointerEvents = dim ? 'none' : '';
        });
    },

    /**
     * Toggle "Keep USB powered while parked".
     *
     * On this platform the SD-card slot shares the USB power domain, so turning USB
     * power OFF lets the head unit sleep on the next ACC-OFF cycle and the SD card
     * loses power while parked. Surveillance therefore CANNOT use the SD card when
     * USB power is off — it must record to Internal storage.
     *
     * Flow when turning OFF while surveillance storage is SD/USB: show a SOTA confirm
     * explaining the consequence; on confirm, switch surveillance storage to Internal
     * and persist BOTH changes together; on cancel, revert the toggle. Turning ON, or
     * turning OFF when already on Internal, persists directly (no prompt).
     */
    toggleKeepUsbPower() {
        const el = document.getElementById('survKeepUsbPower');
        if (!el) return;
        const on = el.checked;
        const previousOn = this.config.keepUsbPowerOnAccOff !== false;
        const self = this;
        const t = (k, fb) => (BYD.i18n && BYD.i18n.t ? (BYD.i18n.t(k) || fb) : fb);

        // Storage that depends on the shared USB/SD power rail. INTERNAL is safe.
        const storage = this.config.surveillanceStorageType || 'INTERNAL';
        const storageNeedsUsbPower = (storage === 'SD_CARD' || storage === 'USB');

        // Turning OFF while surveillance records to SD/USB → confirm + auto-switch.
        if (!on && storageNeedsUsbPower) {
            // The confirmation dialog is the user's consent for the silent storage
            // switch to Internal. If it's unavailable (core.js failed to load /
            // BYD.utils corrupted), fail safe: do NOT auto-confirm — revert the
            // toggle to ON and warn, so storage is never switched without consent.
            if (!BYD.utils || !BYD.utils.confirmDialog) {
                el.checked = true;
                self.config.keepUsbPowerOnAccOff = true;
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(t('surveillance.usb_off_confirm_unavailable',
                        'Confirmation unavailable — cannot turn off USB power safely'), 'error');
                }
                return;
            }

            const proceed = BYD.utils.confirmDialog({
                title: t('surveillance.usb_off_confirm_title', 'Turn off USB power?'),
                body: t('surveillance.usb_off_confirm_body',
                    'The SD card shares power with the USB ports, so it will be unpowered while parked. '
                    + 'Sentry will be switched to Internal storage so recording keeps working. '
                    + 'You can switch back to the SD card after turning USB power on again.'),
                confirmLabel: t('surveillance.usb_off_confirm_ok', 'Turn off & use Internal'),
                cancelLabel: t('common.cancel', 'Cancel'),
                danger: false
            });

            Promise.resolve(proceed).then(function (ok) {
                if (!ok) {
                    // Reverted — restore toggle to ON, no persist. Guard el in case
                    // it was removed from the DOM while the dialog was open (mirrors
                    // the defensive check in _persistKeepUsbPower's catch).
                    if (el) el.checked = true;
                    self.config.keepUsbPowerOnAccOff = true;
                    return;
                }
                // Retain the previous type for rollback if the paired write fails.
                self.config.keepUsbPowerOnAccOff = false;
                const prevStorageType = self.config.surveillanceStorageType || 'INTERNAL';
                self.config.surveillanceStorageType = 'INTERNAL';
                self.markChanged();
                self._persistKeepUsbPower(
                    false, el, /*alsoStorage*/ true, prevStorageType, previousOn);
            }).catch(function () {
                // Dialog threw / rejected — leave USB power ON and keep the toggle in
                // sync so el.checked (OFF) doesn't diverge from config. Guard el in
                // case it was removed from the DOM while the dialog was open.
                if (el) el.checked = true;
                self.config.keepUsbPowerOnAccOff = true;
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(t('surveillance.keep_usb_save_failed', 'Could not save setting'), 'error');
                }
            });
            return;
        }

        // Direct persist (ON, or OFF-while-Internal — no consequence to warn about).
        this.config.keepUsbPowerOnAccOff = on;
        this._persistKeepUsbPower(on, el, /*alsoStorage*/ false, null, previousOn);
    },

    /**
     * Persist the USB-power flag (and optionally the storage switch) to the daemon.
     * Optimistic UI with revert-on-failure. Updates the inline notice + toast.
     *
     * The USB-power flag lives in /api/surveillance/config; the surveillance storage
     * type lives in /api/settings/storage (handled by QualitySettingsApiHandler), so
     * the storage switch is a SEPARATE request chained after the flag persists.
     */
    _persistKeepUsbPower(on, el, alsoStorage, prevStorageType, previousOn) {
        const self = this;
        const t = (k, fb) => (BYD.i18n && BYD.i18n.t ? (BYD.i18n.t(k) || fb) : fb);
        const writeVersion = this._nextImmediateWrite('keepUsbPowerOnAccOff');
        const request = this._enqueueWrite(async () => {
            await this._fetchJson('/api/surveillance/config', {
                keepUsbPowerOnAccOff: on
            });
            if (!alsoStorage) return;
            try {
                await this._fetchJson('/api/settings/storage', {
                    surveillanceStorageType: 'INTERNAL'
                });
            } catch (e) {
                // The two values live in separate endpoints. Restore the first
                // write if the dependent storage switch is rejected.
                try {
                    await this._fetchJson('/api/surveillance/config', {
                        keepUsbPowerOnAccOff: previousOn
                    });
                } catch (_) {}
                throw e;
            }
        });

        request
          .then(() => {
              if (self.savedConfig) {
                  self.savedConfig.keepUsbPowerOnAccOff = on;
                  if (alsoStorage) self.savedConfig.surveillanceStorageType = 'INTERNAL';
              }
              self.markChanged();
              if (!self._isLatestImmediateWrite('keepUsbPowerOnAccOff', writeVersion)) return;
              self.config.keepUsbPowerOnAccOff = on;
              if (el) el.checked = on;
              self.updateUsbPowerStorageNotice();
              if (BYD.utils && BYD.utils.toast) {
                  if (alsoStorage) {
                      BYD.utils.toast(t('surveillance.usb_off_switched_internal',
                          'USB power off — Sentry now records to Internal storage'), 'success');
                  } else {
                      const wakeOnly = self.config.keepUsbPowerControl === 'android_wake_only';
                      const msg = wakeOnly
                          ? (on
                              ? t('surveillance.keep_usb_wake_saved_on',
                                  'The head unit will try to stay awake while parked; USB and SD-card power is not guaranteed')
                              : t('surveillance.keep_usb_wake_saved_off',
                                  'The head unit may sleep while parked (applies from the next switch-off)'))
                          : (on
                              ? t('surveillance.keep_usb_saved_on', 'USB will stay powered while parked')
                              : t('surveillance.keep_usb_saved_off', 'USB will sleep while parked (applies from the next switch-off)'));
                      BYD.utils.toast(msg, 'success');
                  }
              }
              if (alsoStorage) return self.loadStorageType();
          })
          .catch(() => {
              if (!self._isLatestImmediateWrite('keepUsbPowerOnAccOff', writeVersion)) return;
              // Revert toggle + config on failure.
              const persisted = self.savedConfig
                  && typeof self.savedConfig.keepUsbPowerOnAccOff === 'boolean'
                  ? self.savedConfig.keepUsbPowerOnAccOff : previousOn;
              self.config.keepUsbPowerOnAccOff = persisted;
              if (el) el.checked = persisted;
              // Roll back the cached storage type alongside the USB flag.
              if (alsoStorage && prevStorageType) {
                  self.config.surveillanceStorageType = prevStorageType;
              }
              // Recalculate the dirty-diff after reverting config so the Apply button
              // and per-tab "unsaved" markers reflect the rolled-back state. Must run
              // on every revert path (not just alsoStorage), otherwise the direct
              // OFF-while-Internal / ON path leaves the button state stale.
              self.markChanged();
              self.updateUsbPowerStorageNotice();
              if (BYD.utils && BYD.utils.toast) {
                  BYD.utils.toast(t('surveillance.keep_usb_save_failed', 'Could not save setting'), 'error');
              }
          });
    },

    /**
     * Low-power-while-parked master toggle. Drives BOTH pipelines together:
     * camera.surveillanceIdleThrottle (pano surveillance camera) and
     * oemDashcam.idleThrottleWhenParked (OEM forward dashcam). Persists immediately
     * (no Apply button) to /api/settings/unified, optimistic with revert-on-failure.
     * Both flags default OFF, so turning this on is the single opt-in that activates
     * the parked idle frame-rate throttle across the whole recording stack.
     */
    toggleLowPowerMode() {
        const el = document.getElementById('survLowPowerMode');
        if (!el) return;
        const on = el.checked;
        const previous = this.config.lowPowerWhileParked === true;
        const writeVersion = this._nextImmediateWrite('lowPowerWhileParked');
        const self = this;
        const t = (k, fb) => (BYD.i18n && BYD.i18n.t ? (BYD.i18n.t(k) || fb) : fb);

        this.config.lowPowerWhileParked = on;

        const request = this._enqueueWrite(async () => {
            await this._fetchJson('/api/settings/unified', {
                section: 'camera',
                data: { surveillanceIdleThrottle: on }
            });
            try {
                await this._fetchJson('/api/settings/unified', {
                    section: 'oemDashcam',
                    data: { idleThrottleWhenParked: on }
                });
            } catch (e) {
                try {
                    await this._fetchJson('/api/settings/unified', {
                        section: 'camera',
                        data: { surveillanceIdleThrottle: previous }
                    });
                } catch (_) {}
                throw e;
            }
        });

        request.then(function () {
            if (self.savedConfig) self.savedConfig.lowPowerWhileParked = on;
            if (!self._isLatestImmediateWrite('lowPowerWhileParked', writeVersion)) return;
            self.config.lowPowerWhileParked = on;
            if (el) el.checked = on;
            if (BYD.utils && BYD.utils.toast) {
                const msg = on
                    ? t('surveillance.low_power_saved_on', 'Low-power mode on — camera idles at a low frame rate while parked')
                    : t('surveillance.low_power_saved_off', 'Low-power mode off — camera stays at full frame rate while parked');
                BYD.utils.toast(msg, 'success');
            }
        }).catch(function () {
            if (!self._isLatestImmediateWrite('lowPowerWhileParked', writeVersion)) return;
            // Revert on failure so the toggle never diverges from persisted state.
            const persisted = self.savedConfig
                && typeof self.savedConfig.lowPowerWhileParked === 'boolean'
                ? self.savedConfig.lowPowerWhileParked : previous;
            self.config.lowPowerWhileParked = persisted;
            if (el) el.checked = persisted;
            if (BYD.utils && BYD.utils.toast) {
                BYD.utils.toast(t('surveillance.low_power_save_failed', 'Could not save low-power mode'), 'error');
            }
        });
    },

    /**
     * Parked cellular keep-alive toggle. Default OFF: on some models the mobile-data
     * module sleeps a while after ACC OFF, dropping cellular while WiFi survives; when
     * ON the daemon re-asserts the data master switch each parked tick. Persists
     * immediately (no Apply) to /api/surveillance/config, optimistic with
     * revert-on-failure. Pure persist — the daemon snapshots it when the next parked
     * session starts, so an in-flight session is unaffected.
     */
    toggleMobileDataKeepAlive() {
        const el = document.getElementById('survMobileDataKeepAlive');
        if (!el) return;
        const on = el.checked;
        const previous = this.config.mobileDataKeepAlive === true;
        const writeVersion = this._nextImmediateWrite('mobileDataKeepAlive');
        const self = this;
        const t = (k, fb) => (BYD.i18n && BYD.i18n.t ? (BYD.i18n.t(k) || fb) : fb);

        this.config.mobileDataKeepAlive = on;

        this._writeJson('/api/surveillance/config', { mobileDataKeepAlive: on })
          .then(function () {
              if (self.savedConfig) self.savedConfig.mobileDataKeepAlive = on;
              if (!self._isLatestImmediateWrite('mobileDataKeepAlive', writeVersion)) return;
              self.config.mobileDataKeepAlive = on;
              if (el) el.checked = on;
              if (BYD.utils && BYD.utils.toast) {
                  const msg = on
                      ? t('surveillance.mobile_data_keepalive_saved_on', 'Mobile data will stay awake while parked (applies from the next switch-off)')
                      : t('surveillance.mobile_data_keepalive_saved_off', 'Mobile data will be left alone while parked');
                  BYD.utils.toast(msg, 'success');
              }
          }).catch(function () {
              if (!self._isLatestImmediateWrite('mobileDataKeepAlive', writeVersion)) return;
              // Revert so the toggle never diverges from persisted state.
              const persisted = self.savedConfig
                  && typeof self.savedConfig.mobileDataKeepAlive === 'boolean'
                  ? self.savedConfig.mobileDataKeepAlive : previous;
              self.config.mobileDataKeepAlive = persisted;
              if (el) el.checked = persisted;
              if (BYD.utils && BYD.utils.toast) {
                  BYD.utils.toast(t('surveillance.mobile_data_keepalive_save_failed',
                      'Could not save mobile-data setting'), 'error');
              }
          });
    },

    /**
     * A single shared parked-radio preference. Immediate partial writes keep
     * unrelated Apply actions from restoring an older value from this page.
     */
    toggleBluetoothKeepAlive() {
        const toggle = document.getElementById('survBluetoothKeepAlive');
        if (!toggle) return;
        if (!this._hydrated || this._bluetoothWritePending) {
            this.updateBluetoothKeepAliveUI(); return;
        }
        const requested = toggle.checked;
        const previous = this.config.bluetoothKeepAlive === true;
        const version = this._nextImmediateWrite('bluetoothKeepAlive');
        const translate = (key, fallback) => {
            const value = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key) : null;
            return !value || value === key ? fallback : value;
        };
        this._bluetoothWritePending = true;
        this.config.bluetoothKeepAlive = requested;
        this.updateBluetoothKeepAliveUI();
        this._writeJson('/api/surveillance/config', { bluetoothKeepAlive: requested })
            .then(data => {
                if (!this._isLatestImmediateWrite('bluetoothKeepAlive', version)) return;
                const value = data.config && typeof data.config.bluetoothKeepAlive === 'boolean'
                    ? data.config.bluetoothKeepAlive : requested;
                this._bluetoothWritePending = false;
                this.syncBluetoothKeepAlive(value);
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(value
                        ? translate('surveillance.bluetooth_keepalive_saved_on', 'Shared parked Bluetooth enabled')
                        : translate('surveillance.bluetooth_keepalive_saved_off', 'Shared parked Bluetooth disabled'), 'success');
                }
            })
            .catch(() => {
                if (!this._isLatestImmediateWrite('bluetoothKeepAlive', version)) return;
                const persisted = this.savedConfig && typeof this.savedConfig.bluetoothKeepAlive === 'boolean'
                    ? this.savedConfig.bluetoothKeepAlive : previous;
                this._bluetoothWritePending = false;
                this.syncBluetoothKeepAlive(persisted);
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(translate('surveillance.bluetooth_keepalive_save_failed',
                        'Could not save the shared Bluetooth setting'), 'error');
                }
            });
    },

    /**
     * Experimental DiLink 5 BYD-cloud heartbeat. Immediate-save with the same
     * optimistic/revert contract as the neighboring mobile-data toggle.
     * CameraDaemon applies it to the current authoritative ACC state, so OFF
     * stops immediately and ON can start during an already-parked session.
     */
    toggleDi5CloudKeepAlive() {
        const el = document.getElementById('survDi5CloudKeepAlive');
        if (!el) return;
        if (el.disabled) {
            el.checked = (this.config.di5CloudKeepAlive === true);
            return;
        }
        const on = el.checked;
        const previous = this.config.di5CloudKeepAlive === true;
        const writeVersion = this._nextImmediateWrite('di5CloudKeepAlive');
        const self = this;
        const t = (k, fb) => (BYD.i18n && BYD.i18n.t
            ? (BYD.i18n.t(k) || fb) : fb);

        this.config.di5CloudKeepAlive = on;
        this.applyDi5CloudKeepAliveUI();

        this._writeJson('/api/surveillance/config', { di5CloudKeepAlive: on })
          .then(function () {
              if (self.savedConfig) self.savedConfig.di5CloudKeepAlive = on;
              if (!self._isLatestImmediateWrite(
                      'di5CloudKeepAlive', writeVersion)) return;
              self.config.di5CloudKeepAlive = on;
              self.applyDi5CloudKeepAliveUI();
              if (BYD.utils && BYD.utils.toast) {
                  const msg = on
                      ? t('surveillance.di5_cloud_keepalive_saved_on',
                          'DiLink 5 cloud keep-alive enabled')
                      : t('surveillance.di5_cloud_keepalive_saved_off',
                          'DiLink 5 cloud keep-alive disabled');
                  BYD.utils.toast(msg, 'success');
              }
          }).catch(function (error) {
              if (!self._isLatestImmediateWrite(
                      'di5CloudKeepAlive', writeVersion)) return;
              const persisted = self.savedConfig
                  && typeof self.savedConfig.di5CloudKeepAlive === 'boolean'
                  ? self.savedConfig.di5CloudKeepAlive : previous;
              self.config.di5CloudKeepAlive = persisted;
              self.applyDi5CloudKeepAliveUI();
              if (BYD.utils && BYD.utils.toast) {
                  const fallback = error && error.message
                      ? error.message : 'Could not save DiLink 5 cloud keep-alive';
                  BYD.utils.toast(t(
                      'surveillance.di5_cloud_keepalive_save_failed',
                      fallback), 'error');
              }
          });
    },

    /**
     * DI5-only capability/readiness reflection. A previously enabled setting
     * remains switchable OFF after credentials are cleared; only a new enable
     * is blocked until BYD Cloud is verified again.
     */
    applyDi5CloudKeepAliveUI() {
        const row = document.getElementById('survDi5CloudKeepAliveRow');
        const toggle = document.getElementById('survDi5CloudKeepAlive');
        const note = document.getElementById(
            'survDi5CloudKeepAliveCloudNote');
        const supported =
            this.config.di5CloudKeepAliveSupported === true;
        const enabled = this.config.di5CloudKeepAlive === true;
        const cloudReady =
            this.config.di5CloudKeepAliveCloudReady === true
            || this.config.bydCloudEnabled === true;
        const inert = (this.config.operatingMode || 'onAndOff')
            === 'onOnly';

        if (row) row.style.display = supported ? '' : 'none';
        if (toggle) {
            toggle.checked = enabled;
            toggle.disabled = !supported || inert
                || (!cloudReady && !enabled);
        }
        if (note) {
            note.style.display =
                supported && !cloudReady && !inert ? 'block' : 'none';
        }
    },

    /**
     * DiLink 5 parked keep-alive lease.
     * Immediate-save with the same optimistic/revert contract as the DI5 cloud
     * toggle. Turning ON asks for confirmation because the lease spends 12 V
     * battery while parked; turning OFF persists directly. The lease itself
     * (acc_sentry_daemon) picks the change up on its next parked tick, so OFF
     * releases within ~10 s and ON can start during an already-parked session.
     */
    toggleDi5ParkedKeepAlive() {
        const el = document.getElementById('survDi5ParkedKeepAlive');
        if (!el) return;
        if (el.disabled) {
            el.checked = (this.config.di5ParkedKeepAlive === true);
            return;
        }
        const on = el.checked;
        const previous = this.config.di5ParkedKeepAlive === true;
        const self = this;
        const t = (k, fb) => (BYD.i18n && BYD.i18n.t
            ? (BYD.i18n.t(k) || fb) : fb);

        if (!on) {
            this._persistDi5ParkedKeepAlive(false, el, previous);
            return;
        }
        // The dialog is the user's consent for the parked battery cost. If it is
        // unavailable, fail safe: do NOT enable — revert and warn.
        if (!BYD.utils || !BYD.utils.confirmDialog) {
            el.checked = previous;
            self.config.di5ParkedKeepAlive = previous;
            if (BYD.utils && BYD.utils.toast) {
                BYD.utils.toast(t('surveillance.di5_parked_keepalive_confirm_unavailable',
                    'Confirmation unavailable — parked keep-alive was not enabled'), 'error');
            }
            return;
        }
        const proceed = BYD.utils.confirmDialog({
            title: t('surveillance.di5_parked_keepalive_confirm_title',
                'Enable DiLink 5 parked keep-alive?'),
            body: t('surveillance.di5_parked_keepalive_confirm_body',
                'This helps keep the head unit and the car\'s systems awake while the car is '
                + 'off. It works without BYD Cloud or internet access, uses more 12V battery, '
                + 'and depends on the car\'s own software. It stops if the car reports a low 12V '
                + 'battery. After enabling it, check that OverDrive and the cameras still work '
                + 'while the car is parked.'),
            confirmLabel: t('surveillance.di5_parked_keepalive_confirm_ok', 'Enable'),
            cancelLabel: t('common.cancel', 'Cancel'),
            danger: false
        });
        Promise.resolve(proceed).then(function (ok) {
            if (!ok) {
                if (el) el.checked = previous;
                self.config.di5ParkedKeepAlive = previous;
                return;
            }
            self._persistDi5ParkedKeepAlive(true, el, previous);
        }).catch(function () {
            if (el) el.checked = previous;
            self.config.di5ParkedKeepAlive = previous;
            if (BYD.utils && BYD.utils.toast) {
                BYD.utils.toast(t('surveillance.di5_parked_keepalive_save_failed',
                    'Could not save DiLink 5 parked keep-alive'), 'error');
            }
        });
    },

    _persistDi5ParkedKeepAlive(on, el, previous) {
        const self = this;
        const t = (k, fb) => (BYD.i18n && BYD.i18n.t
            ? (BYD.i18n.t(k) || fb) : fb);
        const writeVersion = this._nextImmediateWrite('di5ParkedKeepAlive');
        this.config.di5ParkedKeepAlive = on;
        this.applyDi5ParkedKeepAliveUI();
        this._writeJson('/api/surveillance/config', { di5ParkedKeepAlive: on })
          .then(function () {
              if (self.savedConfig) self.savedConfig.di5ParkedKeepAlive = on;
              if (!self._isLatestImmediateWrite(
                      'di5ParkedKeepAlive', writeVersion)) return;
              self.config.di5ParkedKeepAlive = on;
              self.applyDi5ParkedKeepAliveUI();
              if (BYD.utils && BYD.utils.toast) {
                  const msg = on
                      ? t('surveillance.di5_parked_keepalive_saved_on',
                          'DiLink 5 parked keep-alive enabled (applies while the car is off)')
                      : t('surveillance.di5_parked_keepalive_saved_off',
                          'DiLink 5 parked keep-alive disabled');
                  BYD.utils.toast(msg, 'success');
              }
          }).catch(function (error) {
              if (!self._isLatestImmediateWrite(
                      'di5ParkedKeepAlive', writeVersion)) return;
              const persisted = self.savedConfig
                  && typeof self.savedConfig.di5ParkedKeepAlive === 'boolean'
                  ? self.savedConfig.di5ParkedKeepAlive : previous;
              self.config.di5ParkedKeepAlive = persisted;
              if (el) el.checked = persisted;
              self.applyDi5ParkedKeepAliveUI();
              if (BYD.utils && BYD.utils.toast) {
                  const fallback = error && error.message
                      ? error.message : 'Could not save DiLink 5 parked keep-alive';
                  BYD.utils.toast(t(
                      'surveillance.di5_parked_keepalive_save_failed',
                      fallback), 'error');
              }
          });
    },

    /**
     * DI5-only capability reflection for the parked keep-alive row. Hidden off
     * platform; disabled while the operating mode is onOnly (nothing runs after
     * ACC OFF there, so the switch would be inert).
     */
    applyDi5ParkedKeepAliveUI() {
        // Always visible (no platform capability flag — see config defaults).
        // Only the hydration lock and the onOnly dimming disable the toggle.
        const toggle = document.getElementById('survDi5ParkedKeepAlive');
        const enabled = this.config.di5ParkedKeepAlive === true;
        const inert = (this.config.operatingMode || 'onAndOff')
            === 'onOnly';
        if (toggle) {
            toggle.checked = enabled;
            toggle.disabled = inert;
        }
        const skip = document.getElementById('survDi5ParkedKeepAliveSkipSafeZones');
        if (skip) {
            skip.checked = this.config.di5ParkedKeepAliveSkipSafeZones === true;
            skip.disabled = inert;
        }
        this.renderDi5KeepAliveSafeZones();
        this.renderDi5KeepAliveSafeZoneStatus();
        this.applyDi5SentryKeepAliveNotice();
    },

    /** Load the saved Safe Locations for the keep-alive skip selector. */
    loadDi5KeepAliveSafeZones() {
        if (this._di5KeepAliveSafeZonesRequest) return this._di5KeepAliveSafeZonesRequest;
        const self = this;
        this._di5KeepAliveSafeZonesRequest = fetch('/api/surveillance/safe-locations', { cache: 'no-store' })
            .then(function (resp) { return resp.json(); })
            .then(function (data) {
                if (!data || !Array.isArray(data.zones)) throw new Error('unavailable');
                self._di5KeepAliveSafeZones = data.zones.slice(0, 10);
                self._di5KeepAliveSafeZonesReady = true;
                self._di5KeepAliveSafeZonesError = '';
                self.renderDi5KeepAliveSafeZones();
            })
            .catch(function (err) {
                self._di5KeepAliveSafeZonesError = (err && err.message) || 'unavailable';
                self.renderDi5KeepAliveSafeZones();
            })
            .then(function () { self._di5KeepAliveSafeZonesRequest = null; });
        return this._di5KeepAliveSafeZonesRequest;
    },

    /** Saved lease status: drives the skipped/location-confirmed readout. */
    loadDi5KeepAliveStatus() {
        const self = this;
        return fetch('/api/vehicle/di5-keepalive', { cache: 'no-store' })
            .then(function (resp) { return resp.json(); })
            .then(function (data) {
                if (!data || data.success !== true) return;
                self._di5KeepAliveStatus = data.status || null;
                self.renderDi5KeepAliveSafeZoneStatus();
            })
            .catch(function () { /* diagnostics only */ });
    },

    renderDi5KeepAliveSafeZones() {
        const choices = document.getElementById('survDi5KeepAliveSafeZoneChoices');
        const list = document.getElementById('survDi5KeepAliveSafeZoneList');
        if (!choices) return;
        const self = this;
        const t = function (key, fallback, vars) {
            const v = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key, vars) : null;
            return (v && v !== key) ? v : fallback;
        };
        const ids = (Array.isArray(this.config.di5ParkedKeepAliveSafeZoneIds)
            ? this.config.di5ParkedKeepAliveSafeZoneIds : []).slice(0, 10);
        const inert = (this.config.operatingMode || 'onAndOff') === 'onOnly';
        const unavailable = !this._hydrated || inert || this._di5KeepAliveSafeZoneWritePending;
        if (list) list.disabled = unavailable;
        while (choices.firstChild) choices.removeChild(choices.firstChild);
        const zones = Array.isArray(this._di5KeepAliveSafeZones) ? this._di5KeepAliveSafeZones : [];
        const displayed = [];
        function addChoice(zone, missing) {
            const id = zone && zone.id;
            if (typeof id !== 'string' || !id || displayed.indexOf(id) !== -1) return;
            displayed.push(id);
            const row = document.createElement('label');
            row.className = 'surv-safe-zone-choice' + (missing ? ' is-missing' : '');
            const input = document.createElement('input');
            input.type = 'checkbox';
            input.checked = ids.indexOf(id) !== -1;
            input.disabled = unavailable;
            input.setAttribute('data-zone-id', id);
            const copy = document.createElement('span');
            const name = document.createElement('strong');
            name.textContent = missing
                ? t('surveillance.di5_parked_keepalive_safe_zones_missing', 'Missing safe zone') + ' · ' + id
                : (zone.name || id);
            const detail = document.createElement('small');
            if (missing) {
                detail.textContent = t('surveillance.di5_parked_keepalive_safe_zones_missing_detail',
                    'Saved selection retained. Keep-alive keeps working until you remove it or restore the location.');
            } else {
                const radius = zone.radiusM;
                detail.textContent = (typeof radius === 'number' && radius > 0)
                    ? Math.round(radius) + ' m' : '';
            }
            input.addEventListener('change', function () {
                if (!self._hydrated || inert || self._di5KeepAliveSafeZoneWritePending) {
                    input.checked = ids.indexOf(id) !== -1;
                    return;
                }
                const current = (Array.isArray(self.config.di5ParkedKeepAliveSafeZoneIds)
                    ? self.config.di5ParkedKeepAliveSafeZoneIds : []).slice();
                if (input.checked && current.indexOf(id) === -1) {
                    if (current.length >= 10) {
                        input.checked = false;
                        if (BYD.utils && BYD.utils.toast) {
                            BYD.utils.toast(t('surveillance.di5_parked_keepalive_safe_zones_max',
                                'Choose up to 10 safe zones.'), 'error');
                        }
                        return;
                    }
                    current.push(id);
                } else if (!input.checked) {
                    const idx = current.indexOf(id);
                    if (idx !== -1) current.splice(idx, 1);
                }
                self._persistDi5KeepAliveSafeZoneIds(current);
            });
            copy.appendChild(name);
            copy.appendChild(detail);
            row.appendChild(input);
            row.appendChild(copy);
            choices.appendChild(row);
        }
        zones.forEach(function (zone) { addChoice(zone, false); });
        ids.forEach(function (id) {
            if (displayed.indexOf(id) === -1) addChoice({ id: id }, true);
        });
        if (!displayed.length) {
            const empty = document.createElement('p');
            empty.className = 'surv-safe-zone-hint';
            empty.textContent = this._di5KeepAliveSafeZonesError
                ? t('surveillance.di5_parked_keepalive_safe_zones_load_failed',
                    'Saved safe locations unavailable. Refresh to retry.')
                : this._di5KeepAliveSafeZonesReady
                    ? t('surveillance.di5_parked_keepalive_safe_zones_empty',
                        'No saved safe locations. Add one in Safe locations, then refresh here.')
                    : t('surveillance.di5_parked_keepalive_safe_zones_loading',
                        'Loading saved safe locations…');
            choices.appendChild(empty);
        }
    },

    renderDi5KeepAliveSafeZoneStatus() {
        const panel = document.getElementById('survDi5KeepAliveSafeZoneStatus');
        if (!panel) return;
        const t = function (key, fallback, vars) {
            const v = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key, vars) : null;
            return (v && v !== key) ? v : fallback;
        };
        const master = this.config.di5ParkedKeepAlive === true;
        const option = this.config.di5ParkedKeepAliveSkipSafeZones === true;
        const ids = Array.isArray(this.config.di5ParkedKeepAliveSafeZoneIds)
            ? this.config.di5ParkedKeepAliveSafeZoneIds : [];
        const status = this._di5KeepAliveStatus;
        const skip = status && status.safeZoneSkip ? status.safeZoneSkip : null;
        let state = 'off', title, detail;
        if (!master) {
            title = t('surveillance.di5_parked_keepalive_safe_zones_keepalive_off', 'Parked keep-alive off');
            detail = t('surveillance.di5_parked_keepalive_safe_zones_keepalive_off_detail',
                'Turn on DiLink 5 parked keep-alive to use safe-zone skipping.');
        } else if (!option) {
            title = t('surveillance.di5_parked_keepalive_safe_zones_off', 'Skip in safe zones off');
            detail = t('surveillance.di5_parked_keepalive_safe_zones_off_detail',
                'Parked keep-alive holds the head unit awake everywhere.');
        } else if (!ids.length) {
            state = 'unknown';
            title = t('surveillance.di5_parked_keepalive_safe_zones_choose', 'No safe zones selected');
            detail = t('surveillance.di5_parked_keepalive_safe_zones_choose_detail',
                'Parked keep-alive keeps the head unit awake until you choose at least one safe zone.');
        } else if (skip && skip.active === true) {
            state = 'skipped';
            const zone = skip.zoneName || skip.zoneId || '{zone}';
            title = t('surveillance.di5_parked_keepalive_safe_zones_skipped',
                'Skipped in safe zone {zone}', { zone: zone });
            const reason = skip.reason ? String(skip.reason) + ' — ' : '';
            detail = reason + t('surveillance.di5_parked_keepalive_safe_zones_skipped_detail',
                'DiLink 5 sentry also lets the head unit sleep while keep-alive is skipped.');
        } else if (skip && skip.state === 'OUTSIDE') {
            state = 'outside';
            title = t('surveillance.di5_parked_keepalive_safe_zones_outside',
                'Outside selected safe zones');
            detail = t('surveillance.di5_parked_keepalive_safe_zones_outside_detail',
                'Parked keep-alive holds the head unit awake as usual.');
        } else if (skip && skip.state === 'UNKNOWN') {
            state = 'unknown';
            title = t('surveillance.di5_parked_keepalive_safe_zones_unknown',
                'Location not confirmed');
            detail = t('surveillance.di5_parked_keepalive_safe_zones_unknown_detail',
                'Parked keep-alive keeps working as usual until a fresh location confirms the car is inside a selected safe zone.');
        } else {
            state = 'unknown';
            title = t('surveillance.di5_parked_keepalive_safe_zones_pending',
                'Waiting for the next parked check');
            detail = t('surveillance.di5_parked_keepalive_safe_zones_pending_detail',
                'The decision is made when the car switches off.');
        }
        panel.setAttribute('data-state', state);
        const stateEl = document.getElementById('survDi5KeepAliveSafeZoneState');
        const detailEl = document.getElementById('survDi5KeepAliveSafeZoneDetail');
        if (stateEl) { stateEl.removeAttribute('data-i18n'); stateEl.textContent = title; }
        if (detailEl) { detailEl.removeAttribute('data-i18n'); detailEl.textContent = detail; }
    },

    toggleDi5KeepAliveSkipSafeZones() {
        const el = document.getElementById('survDi5ParkedKeepAliveSkipSafeZones');
        if (!el) return;
        const previous = this.config.di5ParkedKeepAliveSkipSafeZones === true;
        if (el.disabled) { el.checked = previous; return; }
        const on = el.checked;
        const self = this;
        const t = function (key, fallback) {
            const v = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key) : null;
            return (v && v !== key) ? v : fallback;
        };
        const writeVersion = this._nextImmediateWrite('di5ParkedKeepAliveSkipSafeZones');
        this.config.di5ParkedKeepAliveSkipSafeZones = on;
        this.applyDi5ParkedKeepAliveUI();
        this._writeJson('/api/surveillance/config', { di5ParkedKeepAliveSkipSafeZones: on })
          .then(function () {
              if (self.savedConfig) self.savedConfig.di5ParkedKeepAliveSkipSafeZones = on;
              if (!self._isLatestImmediateWrite('di5ParkedKeepAliveSkipSafeZones', writeVersion)) return;
              self.config.di5ParkedKeepAliveSkipSafeZones = on;
              self.applyDi5ParkedKeepAliveUI();
              if (BYD.utils && BYD.utils.toast) {
                  BYD.utils.toast(t(on
                      ? 'surveillance.di5_parked_keepalive_skip_safe_zones_saved_on'
                      : 'surveillance.di5_parked_keepalive_skip_safe_zones_saved_off',
                      on ? 'Skip parked keep-alive in safe zones enabled'
                          : 'Skip parked keep-alive in safe zones disabled'), 'success');
              }
          }).catch(function (error) {
              if (!self._isLatestImmediateWrite('di5ParkedKeepAliveSkipSafeZones', writeVersion)) return;
              const persisted = self.savedConfig
                  && typeof self.savedConfig.di5ParkedKeepAliveSkipSafeZones === 'boolean'
                  ? self.savedConfig.di5ParkedKeepAliveSkipSafeZones : previous;
              self.config.di5ParkedKeepAliveSkipSafeZones = persisted;
              if (el) el.checked = persisted;
              self.applyDi5ParkedKeepAliveUI();
              if (BYD.utils && BYD.utils.toast) {
                  const fallback = (error && error.message)
                      || 'Could not save the safe-zone skip setting';
                  BYD.utils.toast(t('surveillance.di5_parked_keepalive_safe_zones_save_failed',
                      fallback), 'error');
              }
          });
    },

    _persistDi5KeepAliveSafeZoneIds(ids) {
        const selected = (ids || []).filter(function (id) {
            return typeof id === 'string';
        }).slice(0, 10);
        const previous = Array.isArray(this.config.di5ParkedKeepAliveSafeZoneIds)
            ? this.config.di5ParkedKeepAliveSafeZoneIds.slice() : [];
        const self = this;
        const writeVersion = this._nextImmediateWrite('di5ParkedKeepAliveSafeZoneIds');
        this._di5KeepAliveSafeZoneWritePending = true;
        this.config.di5ParkedKeepAliveSafeZoneIds = selected.slice();
        this.applyDi5ParkedKeepAliveUI();
        this._writeJson('/api/surveillance/config', { di5ParkedKeepAliveSafeZoneIds: selected })
          .then(function () {
              self._di5KeepAliveSafeZoneWritePending = false;
              if (self.savedConfig) {
                  self.savedConfig.di5ParkedKeepAliveSafeZoneIds = selected.slice();
              }
              if (!self._isLatestImmediateWrite('di5ParkedKeepAliveSafeZoneIds', writeVersion)) return;
              self.config.di5ParkedKeepAliveSafeZoneIds = selected.slice();
              self.applyDi5ParkedKeepAliveUI();
          }).catch(function () {
              self._di5KeepAliveSafeZoneWritePending = false;
              if (!self._isLatestImmediateWrite('di5ParkedKeepAliveSafeZoneIds', writeVersion)) return;
              self.config.di5ParkedKeepAliveSafeZoneIds = previous;
              self.applyDi5ParkedKeepAliveUI();
              if (BYD.utils && BYD.utils.toast) {
                  const fallback = 'Could not save the safe-zone selection';
                  const v = BYD.i18n && BYD.i18n.t
                      ? BYD.i18n.t('surveillance.di5_parked_keepalive_safe_zones_save_failed')
                      : null;
                  BYD.utils.toast((v && v !== 'surveillance.di5_parked_keepalive_safe_zones_save_failed')
                      ? v : fallback, 'error');
              }
          });
    },

    /**
     * Recommend the parked keep-alive when it is most likely needed: DiLink 5
     * camera mode, operating mode On & Off, keep-alive OFF. On these head units
     * the car suspends ~5 min after switch-off; without the lease the parked
     * holds end in a hard power cut (cold boot, recording lost). Only the
     * QCarCam flavour is detectable, so other DiLink 5 units simply see no
     * note. Cosmetic: never changes a setting by itself.
     */
    applyDi5SentryKeepAliveNotice() {
        const note = document.getElementById('di5SentryKeepAliveNotice');
        if (!note) return;
        const show = this._cameraMode === 'dilink5'
            && (this.config.operatingMode || 'onAndOff') === 'onAndOff'
            && this.config.di5ParkedKeepAlive !== true;
        note.style.display = show ? '' : 'none';
        this.renderSimple();
    },

    /**
     * BYD100F only (#1911): experimental opt-in for parked Surveillance opening the
     * camera. Same immediate-save, optimistic/revert contract as the DI5 parked
     * keep-alive toggle. Turning ON asks for confirmation because a parked camera
     * stream can freeze the car's own cameras until a reboot; turning OFF persists
     * directly. The daemon reads the setting at the next switch-off.
     */
    toggleByd100fParkedSentry() {
        const el = document.getElementById('survByd100fParkedSentry');
        if (!el) return;
        if (el.disabled) {
            el.checked = (this.config.byd100fParkedSentry === true);
            return;
        }
        const on = el.checked;
        const previous = this.config.byd100fParkedSentry === true;
        const self = this;
        const t = (k, fb) => (BYD.i18n && BYD.i18n.t
            ? (BYD.i18n.t(k) || fb) : fb);

        if (!on) {
            this._persistByd100fParkedSentry(false, el, previous);
            return;
        }
        // The dialog is the owner's consent to the camera-freeze risk. If it is
        // unavailable, fail safe: do NOT enable — revert and warn.
        if (!BYD.utils || !BYD.utils.confirmDialog) {
            el.checked = previous;
            self.config.byd100fParkedSentry = previous;
            if (BYD.utils && BYD.utils.toast) {
                BYD.utils.toast(t('surveillance.byd100f_parked_sentry_confirm_unavailable',
                    'Confirmation unavailable — Sentry while parked was not enabled'), 'error');
            }
            return;
        }
        const proceed = BYD.utils.confirmDialog({
            title: t('surveillance.byd100f_parked_sentry_confirm_title',
                'Use the cameras while parked?'),
            body: t('surveillance.byd100f_parked_sentry_confirm_body',
                'Experimental. On BYD100F head units a parked camera stream can freeze '
                + 'the car\'s own cameras (360 and reverse view) until the head unit is '
                + 'rebooted. Owners have seen this after a single night. Turn this on only '
                + 'if you accept that risk.'),
            confirmLabel: t('surveillance.byd100f_parked_sentry_confirm_ok', 'Enable anyway'),
            cancelLabel: t('common.cancel', 'Cancel'),
            danger: true
        });
        Promise.resolve(proceed).then(function (ok) {
            if (!ok) {
                if (el) el.checked = previous;
                self.config.byd100fParkedSentry = previous;
                return;
            }
            self._persistByd100fParkedSentry(true, el, previous);
        }).catch(function () {
            if (el) el.checked = previous;
            self.config.byd100fParkedSentry = previous;
            if (BYD.utils && BYD.utils.toast) {
                BYD.utils.toast(t('surveillance.byd100f_parked_sentry_save_failed',
                    'Could not save the Sentry while parked setting'), 'error');
            }
        });
    },

    _persistByd100fParkedSentry(on, el, previous) {
        const self = this;
        const t = (k, fb) => (BYD.i18n && BYD.i18n.t
            ? (BYD.i18n.t(k) || fb) : fb);
        const writeVersion = this._nextImmediateWrite('byd100fParkedSentry');
        this.config.byd100fParkedSentry = on;
        this.applyByd100fParkedSentryUI();
        this._writeJson('/api/surveillance/config', { byd100fParkedSentry: on })
          .then(function () {
              if (self.savedConfig) self.savedConfig.byd100fParkedSentry = on;
              if (!self._isLatestImmediateWrite(
                      'byd100fParkedSentry', writeVersion)) return;
              self.config.byd100fParkedSentry = on;
              self.applyByd100fParkedSentryUI();
              if (BYD.utils && BYD.utils.toast) {
                  const msg = on
                      ? t('surveillance.byd100f_parked_sentry_saved_on',
                          'Sentry while parked enabled (applies from the next switch-off)')
                      : t('surveillance.byd100f_parked_sentry_saved_off',
                          'Sentry while parked disabled (applies from the next switch-off)');
                  BYD.utils.toast(msg, 'success');
              }
          }).catch(function (error) {
              if (!self._isLatestImmediateWrite(
                      'byd100fParkedSentry', writeVersion)) return;
              const persisted = self.savedConfig
                  && typeof self.savedConfig.byd100fParkedSentry === 'boolean'
                  ? self.savedConfig.byd100fParkedSentry : previous;
              self.config.byd100fParkedSentry = persisted;
              if (el) el.checked = persisted;
              self.applyByd100fParkedSentryUI();
              if (BYD.utils && BYD.utils.toast) {
                  const fallback = error && error.message
                      ? error.message : 'Could not save the Sentry while parked setting';
                  BYD.utils.toast(t(
                      'surveillance.byd100f_parked_sentry_save_failed',
                      fallback), 'error');
              }
          });
    },

    /**
     * BYD100F capability reflection (#1911): the opt-in row and the hero note are
     * shown only when the server reports byd100fParkedSentrySupported. The note
     * stays up while the opt-in is off; the toggle is inert in onOnly mode.
     */
    applyByd100fParkedSentryUI() {
        const supported = this.config.byd100fParkedSentrySupported === true;
        const enabled = this.config.byd100fParkedSentry === true;
        const row = document.getElementById('survByd100fParkedSentryRow');
        if (row) row.style.display = supported ? '' : 'none';
        const toggle = document.getElementById('survByd100fParkedSentry');
        if (toggle) {
            toggle.checked = enabled;
            toggle.disabled = !supported
                || (this.config.operatingMode || 'onAndOff') === 'onOnly';
        }
        const note = document.getElementById('byd100fParkedSentryNotice');
        if (note) note.style.display = (supported && !enabled) ? '' : 'none';
        this.renderSimple();
    },

    /** Notice button: same path as switching the keep-alive toggle ON (consent dialog included). */
    enableDi5ParkedKeepAliveFromNotice() {
        const el = document.getElementById('survDi5ParkedKeepAlive');
        if (!el || el.disabled || this.config.di5ParkedKeepAlive === true) return;
        el.checked = true;
        this.toggleDi5ParkedKeepAlive();
    },

    /**
     * Startup assistance settings. Independent per-control toggles
     * (cpd / lda / elka / dms / slw / chime), each default OFF and each turning ONE
     * driver-assistance feature off at every ignition. Same immediate-save,
     * optimistic/revert contract as the parked keep-alive toggle above: turning
     * ON asks for confirmation (a driver-assistance feature is disabled on every
     * power cycle; a missing dialog fails safe and does NOT enable), turning OFF
     * persists directly. Persisted into the "vehicle" section through
     * POST /api/surveillance/config {assistOff: {<control>: on}} for the
     * next ACC-ON transition. 'whileDriving' is not a
     * control: it lets the selected ones apply even when the car is already moving.
     */
    _assistOffControls: ['cpd', 'lda', 'elka', 'dms', 'slw', 'chime', 'whileDriving'],

    _parkedAssist(control) {
        return !this.config.assistOffAvailable && ((this.config.assistOffParked || {})[control] === true
            || (control === 'slw' && this.config.assistOffSlwOnly === true));
    },

    _assistOffInputId(control) {
        return 'survAssistOff' + control.charAt(0).toUpperCase() + control.slice(1);
    },

    _assistOffEnabled(control) {
        return !!(this.config.assistOff && this.config.assistOff[control] === true);
    },

    _setAssistOffLocal(control, on) {
        if (!this.config.assistOff || typeof this.config.assistOff !== 'object') {
            this.config.assistOff = { cpd: false, lda: false, elka: false, dms: false, slw: false, whileDriving: false };
        }
        this.config.assistOff[control] = (on === true);
    },

    _assistOffScope() {
        if (this.config.assistOffAvailable === true) return 'sealion7';
        return this.config.assistOffDmsAvailable === true ? 'd50f' : 'parked';
    },

    toggleAssistOff(control) {
        if (this._assistOffControls.indexOf(control) < 0) return;
        const el = document.getElementById(this._assistOffInputId(control));
        if (!el) return;
        const previous = this._assistOffEnabled(control);
        const scope = this._assistOffScope();
        if (el.disabled) {
            el.checked = previous;
            return;
        }
        const on = el.checked;
        const self = this;
        const t = (k, fb) => (BYD.i18n && BYD.i18n.t
            ? (BYD.i18n.t(k) || fb) : fb);

        if (!on) {
            this._persistAssistOff(control, false, el, previous);
            return;
        }
        // The dialog is the user's consent to disable a driver-assistance feature at
        // every ignition. If it is unavailable, fail safe: do NOT enable — revert and warn.
        if (!BYD.utils || !BYD.utils.confirmDialog) {
            el.checked = previous;
            self._setAssistOffLocal(control, previous);
            if (BYD.utils && BYD.utils.toast) {
                BYD.utils.toast(t('surveillance.assist_off_confirm_unavailable',
                    'Confirmation unavailable — the setting was not enabled'), 'error');
            }
            return;
        }
        // Body = the row's own name (so the dialog says WHICH feature), then the shared
        // warning; for CPD also the cabin-switch-absent note from the row description.
        const drive = control === 'whileDriving';
        const controlName = drive
            ? t('surveillance.assist_off_while_driving', 'Apply even when already driving')
            : t('surveillance.assist_off_' + control, control.toUpperCase());
        let body = controlName + '. ' + (drive ? t('surveillance.assist_off_while_driving_confirm_body',
            'The selected features are switched off as soon as the car is '
            + 'ready, even if you have already pulled away, instead of being skipped for that start. '
            + 'This changes driver-assistance settings while the car is moving, as the car\'s own '
            + 'settings allow.') : t('surveillance.assist_off_confirm_body',
            'This turns a driver-assistance feature off EVERY time the car turns on, as soon as the '
            + 'car is ready and only while it is stopped (unless '
            + '"Apply even when already driving" is on). Otherwise the car '
            + 'keeps that feature, or turns it back on, at each start. Where the car allows it, '
            + 'OverDrive then checks that the feature is off. Enable it only if you '
            + 'understand what this feature does on your car.'));
        if (this._parkedAssist(control)) {
            body = controlName + '. ' + t('surveillance.assist_off_' + control + '_parked_desc',
                'Only while in Park at 0 km/h. Check this setting on the car.');
        } else if (control === 'cpd') {
            body += ' ' + t('surveillance.assist_off_cpd_desc',
                'For cars with no cabin-camera child presence detection switch, such as the Sealion 7 model.');
        } else if (scope === 'sealion7' && ['dms', 'slw', 'chime'].indexOf(control) >= 0) {
            body += ' ' + t('surveillance.assist_off_reapply_note',
                'If the car turns it back on within the first 5 minutes, OverDrive switches it off again (up to 3 times).');
        }
        const proceed = BYD.utils.confirmDialog({
            title: drive
                ? t('surveillance.assist_off_while_driving_confirm_title',
                    'Turn the selected features off while driving?')
                : t('surveillance.assist_off_confirm_title',
                    'Turn a driver-assistance feature off every time the car turns on?'),
            body: body,
            confirmLabel: t('surveillance.assist_off_confirm_ok', 'Enable'),
            cancelLabel: t('common.cancel', 'Cancel'),
            danger: true
        });
        Promise.resolve(proceed).then(function (ok) {
            if (!ok || scope !== self._assistOffScope() || el.disabled) {
                self.applyAssistOffUI();
                return;
            }
            self._persistAssistOff(control, true, el, previous);
        }).catch(function () {
            self.applyAssistOffUI();
            if (BYD.utils && BYD.utils.toast) {
                BYD.utils.toast(t('surveillance.startup_assist_save_failed',
                    'Could not save the startup assistance setting'), 'error');
            }
        });
    },

    _persistAssistOff(control, on, el, previous) {
        const self = this;
        const t = (k, fb) => (BYD.i18n && BYD.i18n.t
            ? (BYD.i18n.t(k) || fb) : fb);
        const writeKey = 'assistOff.' + this._assistOffScope() + '.' + control;
        const writeVersion = this._nextImmediateWrite(writeKey);
        this._setAssistOffLocal(control, on);
        this.applyAssistOffUI();
        const body = { assistOff: {}, assistOffScope: this._assistOffScope() };
        body.assistOff[control] = on;
        this._writeJson('/api/surveillance/config', body)
          .then(function () {
              if (body.assistOffScope !== self._assistOffScope()) return;
              if (self.savedConfig) {
                  if (!self.savedConfig.assistOff
                          || typeof self.savedConfig.assistOff !== 'object') {
                      self.savedConfig.assistOff = {};
                  }
                  self.savedConfig.assistOff[control] = on;
              }
              if (!self._isLatestImmediateWrite(writeKey, writeVersion)) return;
              self._setAssistOffLocal(control, on);
              self.applyAssistOffUI();
              if (BYD.utils && BYD.utils.toast) {
                  const msg = on
                      ? t('surveillance.assist_off_saved_on',
                          'Saved — applies the next time the car turns on')
                      : t('surveillance.assist_off_saved_off',
                          'Saved');
                  BYD.utils.toast(msg, 'success');
              }
          }).catch(function (error) {
              if (body.assistOffScope !== self._assistOffScope()
                      || !self._isLatestImmediateWrite(writeKey, writeVersion)) return;
              const persisted = self.savedConfig && self.savedConfig.assistOff
                  && typeof self.savedConfig.assistOff[control] === 'boolean'
                  ? self.savedConfig.assistOff[control] : previous;
              self._setAssistOffLocal(control, persisted);
              if (el) el.checked = persisted;
              self.applyAssistOffUI();
              if (BYD.utils && BYD.utils.toast) {
                  const fallback = error && error.message
                      ? error.message : 'Could not save the startup assistance setting';
                  BYD.utils.toast(t('surveillance.startup_assist_save_failed', fallback), 'error');
              }
          });
    },

    // Keep the controls disabled until the server supplies a matching startup profile.
    applyAssistOffUI() {
        const available = this.config.assistOffAvailable === true;
        const d50f = !available && this.config.assistOffDmsAvailable === true;
        const parked = this._assistOffControls.filter(c => this._parkedAssist(c));
        const partial = d50f || parked.length > 0;
        this._assistOffControls.forEach(control => {
            const toggle = document.getElementById(this._assistOffInputId(control));
            if (!toggle) return;
            const on = available || parked.includes(control)
                || (d50f && (control === 'dms' || control === 'slw'));
            toggle.checked = this._assistOffEnabled(control);
            toggle.disabled = !on;
            const row = toggle.closest ? toggle.closest('.setting-row') : null;
            if (row) {
                row.style.opacity = on ? '' : '0.6';
                row.style.display = partial && !on ? 'none' : '';
                if (control !== 'whileDriving') {
                    const suffix = parked.includes(control) ? '_parked_desc'
                        : d50f && control === 'dms' ? '_desc_d50f'
                        : control === 'dms' ? '_readback_desc' : '_desc';
                    this._setAssistOffText(row.querySelector('.setting-desc'),
                        'surveillance.assist_off_' + control + suffix);
                }
            }
        });
        const dmsMode = document.getElementById('survAssistOffDmsMode');
        if (dmsMode) {
            dmsMode.value = (this.config.assistOff || {}).dmsMode === 'distraction' ? 'distraction' : 'all';
            dmsMode.disabled = !available;
        }
        const dmsModeRow = document.getElementById('survAssistOffDmsModeRow');
        if (dmsModeRow) dmsModeRow.style.display = available ? '' : 'none';
        const section = document.getElementById('survAssistOffSection');
        if (section) section.style.display = !d50f && parked.length === 1 ? 'none' : '';
        this._setAssistOffText(section, parked.length ? 'surveillance.assist_off_section_parked'
            : d50f ? 'surveillance.assist_off_section_d50f' : 'surveillance.assist_off_section');
        const hint = document.getElementById('survAssistOffUnavailableHint');
        if (hint) {
            const confirm = this.config.assistOffConfirmModel === true;
            this._setAssistOffText(hint, confirm ? 'surveillance.startup_assist_confirm_model'
                : 'surveillance.startup_assist_unavailable');
            hint.style.display = confirm || !(available || partial) ? 'block' : 'none';
        }
    },

    // Sealion 7 DMS choice, saved at once: all three switches off (default) or distraction alerts only.
    setAssistOffDmsMode(mode) {
        const el = document.getElementById('survAssistOffDmsMode');
        const saved = () => (this.savedConfig && this.savedConfig.assistOff
            && this.savedConfig.assistOff.dmsMode === 'distraction') ? 'distraction' : 'all';
        if (!el || el.disabled || this._assistOffScope() !== 'sealion7'
                || (mode !== 'all' && mode !== 'distraction')) {
            this.applyAssistOffUI();
            return;
        }
        if (!this.config.assistOff || typeof this.config.assistOff !== 'object') this.config.assistOff = {};
        this.config.assistOff.dmsMode = mode;
        const writeKey = 'assistOff.sealion7.dmsMode';
        const writeVersion = this._nextImmediateWrite(writeKey);
        this._writeJson('/api/surveillance/config', { assistOff: { dmsMode: mode }, assistOffScope: 'sealion7' })
            .then(() => {
                if (this.savedConfig) {
                    if (!this.savedConfig.assistOff || typeof this.savedConfig.assistOff !== 'object') {
                        this.savedConfig.assistOff = {};
                    }
                    this.savedConfig.assistOff.dmsMode = mode;
                }
                if (!this._isLatestImmediateWrite(writeKey, writeVersion)) return;
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(this._survT('surveillance.assist_off_saved_on',
                        'Saved — applies the next time the car turns on'), 'success');
                }
            }).catch(error => {
                if (!this._isLatestImmediateWrite(writeKey, writeVersion)) return;
                this.config.assistOff.dmsMode = saved();
                this.applyAssistOffUI();
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(this._survT('surveillance.startup_assist_save_failed',
                        error && error.message ? error.message : 'Could not save the startup assistance setting'), 'error');
                }
            });
    },

    _setAssistOffText(target, key) {
        const el = typeof target === 'string' ? document.getElementById(target) : target;
        if (!el || el.getAttribute('data-i18n') === key) return;
        el.setAttribute('data-i18n', key);
        const text = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key) : '';
        if (text && text !== key) el.textContent = text;
    },

    /**
     * Show/hide the inline "recording to Internal because USB power is off" warning.
     * Visible only when keepUsbPowerOnAccOff is explicitly false. Safe to call any
     * time (load, toggle, storage change).
     */
    updateUsbPowerStorageNotice() {
        const note = document.getElementById('survUsbPowerStorageNotice');
        if (note) {
            note.style.display = (this.config.keepUsbPowerOnAccOff === false) ? 'flex' : 'none';
        }
    },

    setEnvironmentPreset(preset) {
        this.config.environmentPreset = preset;
        document.querySelectorAll('#envPresetBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === preset));
        // Hide Custom button when a real preset is selected
        const customBtn = document.getElementById('envPresetCustom');
        if (customBtn) customBtn.classList.remove('active');

        // Update environment preset hint
        var _eh = document.getElementById('envPresetHint');
        if (_eh) {
            _eh.setAttribute('data-i18n', 'surveillance.env_hint.' + preset);
            _eh.textContent = this.v2EnvPresetHint(preset) || '';
        }

        // Apply preset values to other V2 controls (UI only, not sent yet)
        const p = this.v2Presets[preset];
        if (p) {
            this.config.sensitivityLevel = p.sensitivityLevel;
            this.config.detectionZone = p.detectionZone;
            this.config.loiteringTime = p.loiteringTime;

            // Update sensitivity slider + label + hint
            const sensSlider = document.getElementById('v2SensitivitySlider');
            if (sensSlider) sensSlider.value = p.sensitivityLevel;
            const sensValue = document.getElementById('v2SensitivityValue');
            if (sensValue) {
                sensValue.setAttribute('data-i18n', 'surveillance.v2_sens_label.' + p.sensitivityLevel);
                sensValue.textContent = this.v2SensLabel(p.sensitivityLevel) || p.sensitivityLevel;
            }
            var _sh = document.getElementById('v2SensitivityHint');
            if (_sh) {
                _sh.setAttribute('data-i18n', 'surveillance.v2_sens_hint.' + p.sensitivityLevel);
                _sh.textContent = this.v2SensHint(p.sensitivityLevel) || '';
            }

            // Update detection zone buttons + hint
            document.querySelectorAll('#detectionZoneBtns .btn-toggle').forEach(btn =>
                btn.classList.toggle('active', btn.dataset.value === p.detectionZone));
            var _dh = document.getElementById('detectionZoneHint');
            if (_dh) {
                _dh.setAttribute('data-i18n', 'surveillance.zone_hint.' + p.detectionZone);
                _dh.textContent = this.v2DetectionZoneHint(p.detectionZone) || '';
            }

            // Update loitering slider + label
            const loiterSlider = document.getElementById('loiteringTimeSlider');
            if (loiterSlider) loiterSlider.value = p.loiteringTime;
            const loiterValue = document.getElementById('loiteringTimeValue');
            if (loiterValue) loiterValue.textContent = p.loiteringTime + BYD.units.secondSuffix(true);
            
            // Update shadow filter select
            if (p.shadowFilter !== undefined) {
                this.config.shadowFilter = p.shadowFilter;
                const shadowSelect = document.getElementById('shadowFilterSelect');
                if (shadowSelect) shadowSelect.value = p.shadowFilter;
            }
        }
        this.markChanged();
    },

    updateV2Sensitivity(value) {
        this.config.sensitivityLevel = parseInt(value);
        const label = document.getElementById('v2SensitivityValue');
        if (label) {
            label.setAttribute('data-i18n', 'surveillance.v2_sens_label.' + value);
            label.textContent = this.v2SensLabel(value) || value;
        }
        var _sh = document.getElementById('v2SensitivityHint');
        if (_sh) {
            _sh.setAttribute('data-i18n', 'surveillance.v2_sens_hint.' + value);
            _sh.textContent = this.v2SensHint(value) || '';
        }
        this._deselectPresetIfCustom();
        this.markChanged();
    },

    setDetectionZone(zone) {
        this.config.detectionZone = zone;
        document.querySelectorAll('#detectionZoneBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === zone));
        var _dh = document.getElementById('detectionZoneHint');
        if (_dh) {
            _dh.setAttribute('data-i18n', 'surveillance.zone_hint.' + zone);
            _dh.textContent = this.v2DetectionZoneHint(zone) || '';
        }
        this._deselectPresetIfCustom();
        this.markChanged();
    },

    updateLoiteringTime(value) {
        this.config.loiteringTime = parseInt(value);
        const label = document.getElementById('loiteringTimeValue');
        if (label) label.textContent = value + BYD.units.secondSuffix(true);
        this._deselectPresetIfCustom();
        this.markChanged();
    },

    updateCriticalDwell(value) {
        const n = parseInt(value);
        this.config.criticalDwell = n;
        const label = document.getElementById('criticalDwellValue');
        if (label) label.textContent = (n === 0) ? (BYD.i18n.t('surveillance.critical_dwell_instant') || 'Instant') : n + BYD.units.secondSuffix(true);
        this.markChanged();
    },

    updateApproachTrigger(value) {
        const n = parseInt(value);
        this.config.approachTrigger = n;
        const label = document.getElementById('approachTriggerValue');
        if (label) label.textContent = (n === 0) ? BYD.i18n.t('surveillance.approach_off') || 'Off' : n + BYD.units.secondSuffix(true);
        // Independent of the environment presets — does not deselect one.
        this.markChanged();
    },

    updateShadowFilter(value) {
        this.config.shadowFilter = parseInt(value);
        const hint = document.getElementById('shadowFilterHint');
        if (hint) {
            hint.setAttribute('data-i18n', 'surveillance.shadow_hint.' + this.config.shadowFilter);
            hint.textContent = BYD.i18n.t('surveillance.shadow_hint.' + this.config.shadowFilter) || '';
        }
        this.markChanged();
    },

    updateMotionSalience() {
        var el = document.getElementById('v2MotionSalience');
        this.config.motionSalienceEnabled = (el && el.checked) || false;
        this.markChanged();
    },

    updateDiscardEmptyMotion() {
        var el = document.getElementById('v2DiscardEmptyMotion');
        this.config.discardEmptyBrightMotionEvents = (el && el.checked) || false;
        // The night sub-toggle only makes sense while the primary discard is on;
        // disable + visually gray it out when the parent is off.
        this._syncNightDiscardEnabled();
        this.markChanged();
    },

    updateDiscardEmptyMotionAtNight() {
        var el = document.getElementById('v2DiscardEmptyMotionNight');
        this.config.discardEmptyMotionAtNight = (el && el.checked) || false;
        this.markChanged();
    },

    _syncNightDiscardEnabled() {
        var parentOn = !!this.config.discardEmptyBrightMotionEvents;
        var row = document.getElementById('discardEmptyMotionNightRow');
        var nightEl = document.getElementById('v2DiscardEmptyMotionNight');
        if (nightEl) nightEl.disabled = !parentOn;
        if (row) row.style.opacity = parentOn ? '1' : '0.45';
    },
    
    _deselectPresetIfCustom() {
        // Check if current values match ANY preset
        let matchedPreset = null;
        for (const [name, p] of Object.entries(this.v2Presets)) {
            if (this.config.sensitivityLevel == p.sensitivityLevel &&
                this.config.detectionZone === p.detectionZone &&
                this.config.loiteringTime == p.loiteringTime) {
                matchedPreset = name;
                break;
            }
        }
        
        const customBtn = document.getElementById('envPresetCustom');
        if (matchedPreset) {
            // Values match a known preset — highlight it
            this.config.environmentPreset = matchedPreset;
            document.querySelectorAll('#envPresetBtns .btn-toggle').forEach(btn =>
                btn.classList.toggle('active', btn.dataset.value === matchedPreset));
            if (customBtn) customBtn.classList.remove('active');
            var _eh = document.getElementById('envPresetHint');
            if (_eh) {
                _eh.setAttribute('data-i18n', 'surveillance.env_hint.' + matchedPreset);
                _eh.textContent = this.v2EnvPresetHint(matchedPreset) || '';
            }
        } else {
            // No preset matches — show Custom
            document.querySelectorAll('#envPresetBtns .btn-toggle').forEach(btn =>
                btn.classList.remove('active'));
            if (customBtn) customBtn.classList.add('active');
            var _eh = document.getElementById('envPresetHint');
            if (_eh) {
                _eh.setAttribute('data-i18n', 'surveillance.custom_config');
                _eh.textContent = BYD.i18n.t('surveillance.custom_config');
            }
        }
    },

    updateV2Cameras() {
        this.config.cameraFront = document.getElementById('v2CameraFront').checked;
        this.config.cameraRight = document.getElementById('v2CameraRight').checked;
        this.config.cameraLeft = document.getElementById('v2CameraLeft').checked;
        this.config.cameraRear = document.getElementById('v2CameraRear').checked;
        this.markChanged();
    },

    /**
     * Side-cam Boost: writes overrides into quadrantOverrides Q1 (right) and
     * Q3 (left). Disabling the boost removes both keys so the side cams
     * inherit the global sensitivity / zone again.
     */
    _writeSideCamOverrides(sens, zone) {
        const ov = Object.assign({}, this.config.quadrantOverrides || {});
        if (sens == null && zone == null) {
            delete ov.Q1;
            delete ov.Q3;
        } else {
            const perQ = {};
            if (sens != null) perQ.sensitivityLevel = parseInt(sens);
            if (zone != null) perQ.detectionZone = zone;
            ov.Q1 = perQ;
            ov.Q3 = Object.assign({}, perQ);
        }
        this.config.quadrantOverrides = ov;
    },

    updateSideCamBoost() {
        const on = document.getElementById('sideCamBoostEnabled').checked;
        const ctl = document.getElementById('sideCamBoostControls');
        if (ctl) ctl.style.display = on ? '' : 'none';
        if (on) {
            const sens = parseInt(document.getElementById('sideCamSensSlider').value);
            const activeZoneBtn = document.querySelector('#sideCamZoneBtns .btn-toggle.active');
            const zone = activeZoneBtn ? activeZoneBtn.dataset.value : 'extended';
            this._writeSideCamOverrides(sens, zone);
        } else {
            this._writeSideCamOverrides(null, null);
        }
        this.markChanged();
    },

    updateSideCamSens(value) {
        const sens = parseInt(value);
        const valEl = document.getElementById('sideCamSensValue');
        if (valEl) {
            valEl.setAttribute('data-i18n', 'surveillance.v2_sens_label.' + sens);
            valEl.textContent = this.v2SensLabel(sens) || sens;
        }
        const activeZoneBtn = document.querySelector('#sideCamZoneBtns .btn-toggle.active');
        const zone = activeZoneBtn ? activeZoneBtn.dataset.value : 'extended';
        this._writeSideCamOverrides(sens, zone);
        this.markChanged();
    },

    setSideCamZone(zone) {
        document.querySelectorAll('#sideCamZoneBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === zone));
        const sens = parseInt(document.getElementById('sideCamSensSlider').value);
        this._writeSideCamOverrides(sens, zone);
        this.markChanged();
    },

    updateTelegramStartPing() {
        const el = document.getElementById('v2TelegramSendStartPing');
        if (!el) return;
        this.config.telegramSendStartPing = el.checked;
        this._persistTelegramFields(['telegramSendStartPing']);
    },

    /**
     * Per-tier Telegram filter handler. Wires the three new toggles
     * (Notice / Alert / Critical) into config and persists immediately
     * — the Telegram block lives on notifications.html, which has no
     * Apply button, so we can't rely on the surveillance.html partial-save
     * path here.
     */
    updateTelegramTiers() {
        const n = document.getElementById('v2TelegramNotices');
        const a = document.getElementById('v2TelegramAlerts');
        const c = document.getElementById('v2TelegramCritical');
        if (n) this.config.telegramNotices = n.checked;
        if (a) this.config.telegramAlerts = a.checked;
        if (c) this.config.telegramCritical = c.checked;
        this._persistTelegramFields(['telegramNotices', 'telegramAlerts', 'telegramCritical']);
    },

    /**
     * Immediate save for the v2Telegram* toggles on the Notifications →
     * Telegram tab. Mirrors TelegramPrefs.save() over on
     * /api/telegram/preferences: edit lands in this.config, POST it
     * straight to /api/surveillance/config, and on success sync
     * savedConfig so the dirty diff (and any sibling Apply button on
     * surveillance.html) doesn't think this tab is still pending. On
     * failure, revert the in-memory + checkbox state so the UI doesn't
     * pretend the change was persisted.
     */
    _persistTelegramFields(fields) {
        const prev = {};
        const body = {};
        const writeKey = 'telegram:' + fields.join(',');
        const writeVersion = this._nextImmediateWrite(writeKey);
        for (let i = 0; i < fields.length; i++) {
            const k = fields[i];
            prev[k] = this.savedConfig ? this.savedConfig[k] : undefined;
            body[k] = this.config[k];
        }
        const self = this;
        // Tier toggles share IDs with the surveillance.html version. Map the
        // config keys we just sent to their checkbox elements so we can
        // re-paint after the network round-trip — Chrome 58 WebView can
        // visually drop the click flip when the synchronous AndroidBridge
        // POST resolves in the same microtask as the change event, leaving
        // the slider stuck on the old position even though the underlying
        // checkbox.checked is correct. Re-asserting .checked from the
        // authoritative this.config value forces a paint pass.
        const fieldToToggleId = {
            telegramSendStartPing: 'v2TelegramSendStartPing',
            telegramNotices:       'v2TelegramNotices',
            telegramAlerts:        'v2TelegramAlerts',
            telegramCritical:      'v2TelegramCritical'
        };
        function repaintToggles() {
            for (let i = 0; i < fields.length; i++) {
                const k = fields[i];
                const id = fieldToToggleId[k];
                if (!id) continue;
                const el = document.getElementById(id);
                if (!el) continue;
                const want = !!self.config[k];
                // Toggle .checked twice — assigning the same value is a
                // no-op on most engines and won't cause a re-paint, so
                // flip-then-restore around a forced reflow on the slider
                // sibling.
                const slider = el.parentNode && el.parentNode.querySelector('.toggle-slider');
                el.checked = !want;
                if (slider) { void slider.offsetHeight; }
                el.checked = want;
            }
        }
        function safeToast(key, fallback, kind) {
            if (!(BYD.utils && BYD.utils.toast)) return;
            const localized = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key) : null;
            BYD.utils.toast(localized || fallback, kind);
        }
        this._writeJson('/api/surveillance/config', body)
          .then(() => {
              if (self.savedConfig) {
                  for (let i = 0; i < fields.length; i++) {
                      self.savedConfig[fields[i]] = body[fields[i]];
                  }
              }
              self.markChanged();
              if (!self._isLatestImmediateWrite(writeKey, writeVersion)) return;
              for (let i = 0; i < fields.length; i++) {
                  self.config[fields[i]] = body[fields[i]];
              }
              repaintToggles();
              safeToast('telegram.prefs_saved', 'Preferences saved', 'success');
          })
          .catch(() => {
              if (!self._isLatestImmediateWrite(writeKey, writeVersion)) return;
              for (let i = 0; i < fields.length; i++) {
                  const k = fields[i];
                  if (self.savedConfig && self.savedConfig[k] !== undefined) {
                      self.config[k] = self.savedConfig[k];
                  } else if (prev[k] !== undefined) {
                      self.config[k] = prev[k];
                  }
              }
              repaintToggles();
              safeToast('telegram.prefs_save_failed', 'Could not save preferences', 'error');
          });
    },

    /**
     * Reflect the Telegram-bot pairing state in the tier filter UI. The
     * tier toggles + the two-stage start-ping are functionally inert when
     * the bot isn\'t paired (engine still calls TelegramNotifier, daemon
     * just answers "Owner not set" and drops the message), so we visually
     * disable them and show an inline warning so the user understands
     * why their toggles don\'t produce messages. Re-runs on every config
     * refresh (every 10s) so freshly-paired bots un-grey live without a
     * page reload.
     */
    async refreshTelegramAvailability() {
        let paired = false;
        try {
            const r = await fetch('/api/settings/telegram-status');
            if (r.ok) {
                const j = await r.json();
                paired = !!(j && j.enabled);
            }
        } catch (e) {
            // Network blip / endpoint missing on older builds — treat as
            // "unknown" and leave toggles enabled so we don\'t block users
            // on a transient failure.
            paired = true;
        }
        const group = document.getElementById('v2TelegramTierGroup');
        const warning = document.getElementById('v2TelegramTierWarning');
        const startPing = document.getElementById('v2TelegramSendStartPing');
        const tierIds = ['v2TelegramNotices', 'v2TelegramAlerts', 'v2TelegramCritical'];

        const setDisabled = (el, dis) => {
            if (!el) return;
            el.disabled = dis;
            const row = el.closest('.setting-row');
            if (row) {
                row.style.opacity = dis ? '0.55' : '';
                row.style.pointerEvents = dis ? 'none' : '';
            }
        };
        setDisabled(startPing, !paired);
        for (const id of tierIds) setDisabled(document.getElementById(id), !paired);
        if (warning) warning.style.display = paired ? 'none' : 'block';
        if (group) group.dataset.telegramPaired = paired ? '1' : '0';
    },

    updateV2Dev() {
        var heatmapEl = document.getElementById('v2MotionHeatmap');
        var filterEl = document.getElementById('v2FilterDebugLog');
        const heatmapOn = (heatmapEl && heatmapEl.checked) || false;
        const wasOn = this.config.motionHeatmap;
        this.config.motionHeatmap = heatmapOn;
        this.config.filterDebugLog = (filterEl && filterEl.checked) || false;

        // Start/stop heatmap when toggle changes
        if (heatmapOn && !wasOn) {
            this.startHeatmap();
        } else if (!heatmapOn && wasOn) {
            this.stopHeatmap();
        }

        this.markChanged();
    },

    // ==================== Motion Heatmap Overlay ====================

    _heatmapInterval: null,
    _heatmapCanvas: null,
    _heatmapWasRunning: false,
    _heatmapPollGeneration: 0,
    _heatmapRequestInFlight: false,

    /**
     * Start the motion heatmap overlay.
     * Creates a canvas over the live stream container and polls at 3 FPS.
     */
    startHeatmap() {
        if (this._heatmapInterval) return; // Already running

        const container = document.getElementById('videoDisplayArea');
        if (!container) {
            console.log('[Heatmap] No video display area found — skipping');
            return;
        }

        // Create canvas overlay if not exists
        if (!this._heatmapCanvas) {
            const canvas = document.createElement('canvas');
            canvas.id = 'heatmapOverlay';
            canvas.width = 1280;
            canvas.height = 960;
            canvas.style.cssText = 'position:absolute;top:0;left:0;width:100%;height:100%;pointer-events:none;z-index:15;';
            container.style.position = 'relative';
            container.appendChild(canvas);
            this._heatmapCanvas = canvas;
        }

        this._heatmapCanvas.style.display = 'block';

        // Schedule the next poll only after the previous request has settled.
        // setInterval(async ...) can overlap requests when the daemon or vehicle
        // is busy, building a queue of stale heatmap responses.
        const generation = ++this._heatmapPollGeneration;
        this._heatmapInterval = setTimeout(() => this._pollHeatmap(generation), 333);
        console.log('[Heatmap] Started polling at up to 3 FPS');
    },

    /**
     * Stop the motion heatmap overlay and clean up.
     */
    stopHeatmap() {
        // Invalidate any in-flight request as well as the pending timeout.
        this._heatmapPollGeneration++;
        if (this._heatmapInterval) {
            clearTimeout(this._heatmapInterval);
            this._heatmapInterval = null;
        }

        if (this._heatmapCanvas) {
            this._heatmapCanvas.remove();
            this._heatmapCanvas = null;
        }

        console.log('[Heatmap] Stopped');
    },

    /**
     * Fetch heatmap data and draw on canvas.
     */
    async _pollHeatmap(generation) {
        const canvas = this._heatmapCanvas;
        if (!canvas || generation !== this._heatmapPollGeneration) return;

        // A request from a stopped session may still be settling. Do not let a
        // rapid restart overlap it; retry after the normal idle interval.
        if (this._heatmapRequestInFlight) {
            this._heatmapInterval = setTimeout(() => this._pollHeatmap(generation), 333);
            return;
        }
        this._heatmapRequestInFlight = true;

        try {
            const resp = await fetch('/api/surveillance/heatmap');
            const data = await resp.json();
            // A stop/restart may happen while fetch is pending. Never paint an
            // old response onto a removed canvas or a newer heatmap session.
            if (generation !== this._heatmapPollGeneration || canvas !== this._heatmapCanvas) return;
            if (data && data.quadrants) {
                // Override viewMode with client-side stream selection if available.
                // BYD.stream tracks which camera the user selected — use that
                // so the heatmap matches what's visible on screen.
                if (typeof BYD !== 'undefined' && BYD.stream && BYD.stream.currentViewMode >= 0) {
                    data.viewMode = BYD.stream.currentViewMode;
                }
                this._drawHeatmap(canvas, data);
            }
        } catch (e) {
            // Surveillance not running or API error — clear the canvas
            if (generation === this._heatmapPollGeneration && canvas === this._heatmapCanvas) {
                const ctx = canvas.getContext('2d');
                if (ctx) ctx.clearRect(0, 0, canvas.width, canvas.height);
            }
        } finally {
            this._heatmapRequestInFlight = false;
            // Fixed-delay polling provides backpressure: at most one request is
            // in flight, with a 333ms idle gap after each completed request.
            if (generation === this._heatmapPollGeneration && canvas === this._heatmapCanvas) {
                this._heatmapInterval = setTimeout(() => this._pollHeatmap(generation), 333);
            }
        }
    },

    /**
     * Draw the heatmap overlay on the canvas.
     * 
     * In mosaic mode (viewMode=0), draws a 2x2 grid matching the recorder's
     * mosaic (Q0=front, Q1=right, Q2=rear, Q3=left):
     *   [0: FRONT]  [1: RIGHT]
     *   [2: REAR ]  [3: LEFT ]
     *
     * In single-camera mode (viewMode=1-4), draws only the active quadrant
     * filling the full canvas. viewMode mapping: 1=Front, 2=Right, 3=Rear, 4=Left.
     *
     * Each quadrant has gridCols x gridRows blocks with confidence values.
     * Blocks are color-coded: green (low) → yellow (medium) → red (high).
     */
    _drawHeatmap(canvas, data) {
        var ctx = canvas.getContext('2d');
        if (!ctx) return;

        var cw = canvas.width;
        var ch = canvas.height;
        ctx.clearRect(0, 0, cw, ch);

        var gridCols = data.gridCols || 10;
        var gridRows = data.gridRows || 7;
        // Geometry-aware responses use fixed pixel cells and a clipped last row.
        // Retain uniform rendering only for servers that supply no geometry.
        var pixelGrid = data.blockSize > 0 && data.quadrantWidth > 0 && data.quadrantHeight > 0;

        // viewMode: 0=Mosaic, 1=Front, 2=Right, 3=Rear, 4=Left, 5=Raw, 6=OEM Dashcam
        var viewMode = data.viewMode || 0;

        // Views 5 (raw debug) and 6 (OEM Dashcam) have no AVM
        // surveillance/heatmap pipeline behind them. Skip the overlay
        // entirely so we don't paint stale AVM quadrant data on top of
        // the raw / DVR stream — the canvas was already cleared above.
        if (viewMode === 5 || viewMode === 6) return;

        // Map viewMode to quadrant ID. Quadrant order is Q0=front, Q1=right,
        // Q2=rear, Q3=left (MotionPipelineV2.QUADRANT_NAMES) and the stream's
        // single-view modes are 1=front, 2=right, 3=rear, 4=left (the uViewMode
        // branches in GpuStreamScaler's fragment shader), so this is the identity
        // shift. It previously mapped 3→3 and 4→2, painting the LEFT camera's
        // blocks while the user was watching the REAR stream and vice versa.
        var viewModeToQuadrant = { 1: 0, 2: 1, 3: 2, 4: 3 };
        var singleQuadrant = (viewMode > 0) ? viewModeToQuadrant[viewMode] : -1;
        
        // In single-camera mode, the heatmap fills the full canvas
        // In mosaic mode, each quadrant takes a quarter
        var isSingle = singleQuadrant >= 0;
        var quadW = isSingle ? cw : cw / 2;
        var quadH = isSingle ? ch : ch / 2;
        var blockW = pixelGrid ? quadW * data.blockSize / data.quadrantWidth : quadW / gridCols;
        var blockH = pixelGrid ? quadH * data.blockSize / data.quadrantHeight : quadH / gridRows;

        // Mosaic layout, matching the recorder's output and the GL shader's
        // uViewMode==0 rearrange: Front=TL, Right=TR, Rear=BL, Left=BR.
        // Q2 is REAR (bottom-LEFT) and Q3 is LEFT (bottom-RIGHT) — these two were
        // transposed in both the positions and the labels, which is what made
        // left-camera motion appear as rear-camera motion on the debug heatmap.
        var quadPositions = [
            [0, 0],  // 0: front — top-left
            [1, 0],  // 1: right — top-right
            [0, 1],  // 2: rear  — bottom-left
            [1, 1]   // 3: left  — bottom-right
        ];
        var quadLabels = [
            BYD.i18n.t('surveillance.camera_front'),
            BYD.i18n.t('surveillance.camera_right'),
            BYD.i18n.t('surveillance.camera_rear'),
            BYD.i18n.t('surveillance.camera_left')
        ];
        var threatLabels = [
            '',
            BYD.i18n.t('surveillance.heatmap_threat_low'),
            BYD.i18n.t('surveillance.heatmap_threat_medium'),
            BYD.i18n.t('surveillance.heatmap_threat_high'),
            BYD.i18n.t('surveillance.heatmap_threat_critical')
        ];

        for (var qi = 0; qi < data.quadrants.length; qi++) {
            var q = data.quadrants[qi];
            
            // In single-camera mode, only draw the active quadrant
            if (isSingle && q.id !== singleQuadrant) continue;
            
            var pos = quadPositions[q.id];
            if (!pos) continue;

            // In single mode, always draw at (0,0) filling full canvas
            var qx = isSingle ? 0 : pos[0] * quadW;
            var qy = isSingle ? 0 : pos[1] * quadH;

            // Quadrant border (thin white line) — only in mosaic mode
            if (!isSingle) {
                ctx.strokeStyle = 'rgba(255, 255, 255, 0.15)';
                ctx.lineWidth = 1;
                ctx.strokeRect(qx, qy, quadW, quadH);
            }

            // Camera label (top-left of each quadrant)
            ctx.font = 'bold 14px Inter, sans-serif';
            ctx.textAlign = 'left';
            ctx.textBaseline = 'top';

            // Disabled quadrant
            if (!q.enabled) {
                ctx.fillStyle = 'rgba(128, 128, 128, 0.25)';
                ctx.fillRect(qx, qy, quadW, quadH);
                ctx.fillStyle = 'rgba(255, 255, 255, 0.5)';
                ctx.fillText(BYD.i18n.t('surveillance.heatmap_camera_off', {camera: quadLabels[q.id]}), qx + 8, qy + 6);
                continue;
            }

            // Suppressed quadrant (brightness shift detected)
            if (q.suppressed) {
                ctx.fillStyle = 'rgba(59, 130, 246, 0.20)';
                ctx.fillRect(qx, qy, quadW, quadH);
                ctx.fillStyle = 'rgba(147, 197, 253, 0.8)';
                ctx.fillText(BYD.i18n.t('surveillance.heatmap_camera_light_shift', {camera: quadLabels[q.id]}), qx + 8, qy + 6);
                continue;
            }

            // Draw confidence blocks with smooth gradient
            var activeCount = 0;
            if (q.confidence && q.confidence.length > 0) {
                for (var i = 0; i < q.confidence.length; i++) {
                    var c = q.confidence[i];
                    if (c <= 0) continue;

                    var col = i % gridCols;
                    var row = Math.floor(i / gridCols);
                    if (row >= gridRows) continue;
                    var bx = qx + col * blockW;
                    var by = qy + row * blockH;
                    var cellH = pixelGrid
                            ? Math.min(data.blockSize, data.quadrantHeight - row * data.blockSize)
                                * quadH / data.quadrantHeight : blockH;
                    if (cellH <= 0) continue;
                    activeCount++;

                    // Smooth color gradient: green → yellow → red
                    var r, g, b, a;
                    if (c < 0.40) {
                        var t = c / 0.40;
                        r = Math.round(34 + (234 - 34) * t);
                        g = Math.round(197 + (179 - 197) * t);
                        b = Math.round(94 + (8 - 94) * t);
                        a = 0.25 + 0.15 * t;
                    } else {
                        var t = (c - 0.40) / 0.60;
                        r = Math.round(234 + (239 - 234) * t);
                        g = Math.round(179 - 179 * t);
                        b = Math.round(8 + (68 - 8) * t);
                        a = 0.40 + 0.25 * t;
                    }
                    ctx.fillStyle = 'rgba(' + r + ',' + g + ',' + b + ',' + a.toFixed(2) + ')';
                    ctx.fillRect(bx + 1, by + 1, Math.max(0, blockW - 2), Math.max(0, cellH - 2));
                }
            }

            // Camera label with active block count
            var threat = q.threatLevel || 0;
            var labelColor = threat >= 3 ? 'rgba(239, 68, 68, 0.9)' :
                             threat >= 2 ? 'rgba(234, 179, 8, 0.9)' :
                             activeCount > 0 ? 'rgba(34, 197, 94, 0.9)' :
                             'rgba(255, 255, 255, 0.5)';
            ctx.fillStyle = labelColor;
            var label = quadLabels[q.id];
            if (activeCount > 0) {
                label += '  ' + BYD.i18n.t('surveillance.heatmap_blocks', {n: activeCount});
                if (threat > 0 && threat < threatLabels.length) {
                    label += ' · ' + threatLabels[threat];
                }
            }
            var labelWidth = ctx.measureText(label).width + 12;
            ctx.fillStyle = 'rgba(0, 0, 0, 0.6)';
            ctx.fillRect(qx + 4, qy + 3, labelWidth, 20);
            ctx.fillStyle = labelColor;
            ctx.fillText(label, qx + 8, qy + 6);
        }

        // Legend (bottom-center)
        var legendY = ch - 24;
        var legendX = cw / 2 - 120;
        ctx.fillStyle = 'rgba(0, 0, 0, 0.6)';
        ctx.fillRect(legendX - 8, legendY - 4, 256, 22);
        ctx.font = '11px Inter, sans-serif';
        ctx.textAlign = 'left';
        ctx.textBaseline = 'middle';
        // Green
        ctx.fillStyle = 'rgba(34, 197, 94, 0.7)';
        ctx.fillRect(legendX, legendY, 12, 12);
        ctx.fillStyle = 'rgba(255,255,255,0.7)';
        ctx.fillText(BYD.i18n.t('surveillance.heatmap_legend_low'), legendX + 16, legendY + 6);
        // Yellow
        ctx.fillStyle = 'rgba(234, 179, 8, 0.7)';
        ctx.fillRect(legendX + 55, legendY, 12, 12);
        ctx.fillStyle = 'rgba(255,255,255,0.7)';
        ctx.fillText(BYD.i18n.t('surveillance.heatmap_legend_medium'), legendX + 71, legendY + 6);
        // Red
        ctx.fillStyle = 'rgba(239, 68, 68, 0.7)';
        ctx.fillRect(legendX + 130, legendY, 12, 12);
        ctx.fillStyle = 'rgba(255,255,255,0.7)';
        ctx.fillText(BYD.i18n.t('surveillance.heatmap_legend_high'), legendX + 146, legendY + 6);
        // Blue
        ctx.fillStyle = 'rgba(59, 130, 246, 0.7)';
        ctx.fillRect(legendX + 190, legendY, 12, 12);
        ctx.fillStyle = 'rgba(255,255,255,0.7)';
        ctx.fillText(BYD.i18n.t('surveillance.heatmap_legend_suppressed'), legendX + 206, legendY + 6);
    },

    updateV2UI() {
        // ACC-OFF mode — reflect the loaded value on the toggle group and
        // refresh the dim state of dependent cards. Default to 'smart' if
        // the server omitted the field (older daemon build).
        const accOffMode = this.config.accOffMode || 'smart';
        document.querySelectorAll('#accOffModeBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === accOffMode));
        this.applyAccOffModeUI();

        // Arm mode — reflect the loaded value on the toggle group and refresh
        // its hint. Default to 'lock' if the server omitted the field (older
        // daemon build).
        const armMode = this.config.armMode || 'lock';
        document.querySelectorAll('#armModeBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === armMode));
        this.applyArmModeUI();

        // Operating mode — reflect the loaded value on the toggle group and refresh
        // its hint. Default to 'onAndOff' if the server omitted the field (older daemon
        // build) so the switch shows the real out-of-box default.
        const operatingMode = this.config.operatingMode || 'onAndOff';
        document.querySelectorAll('#operatingModeBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === operatingMode));
        this.applyOperatingModeUI();

        // Keep USB powered while parked — default true when the server omits the
        // field (older daemon build) so the switch shows the real out-of-box default.
        const keepUsb = document.getElementById('survKeepUsbPower');
        if (keepUsb) keepUsb.checked = (this.config.keepUsbPowerOnAccOff !== false);
        const wakeOnly = this.config.keepUsbPowerControl === 'android_wake_only';
        const keepUsbName = document.getElementById('survKeepUsbPowerName');
        const keepUsbDesc = document.getElementById('survKeepUsbPowerDesc');
        const keepUsbNote = document.getElementById('survKeepUsbPowerCapabilityNote');
        // Swap the element's data-i18n key (not just its text) so a live
        // locale change re-hydrates the variant that is actually showing.
        const swapKeepUsbText = (el, wakeKey, wakeFallback) => {
            if (!el) return;
            if (!el.dataset.vehiclePowerText) {
                el.dataset.vehiclePowerText = el.textContent;
                el.dataset.vehiclePowerKey = el.getAttribute('data-i18n') || '';
            }
            const key = wakeOnly ? wakeKey : el.dataset.vehiclePowerKey;
            if (key) el.setAttribute('data-i18n', key);
            const localized = key && BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key) : null;
            el.textContent = (localized && localized !== key)
                ? localized
                : (wakeOnly ? wakeFallback : el.dataset.vehiclePowerText);
        };
        swapKeepUsbText(keepUsbName, 'surveillance.keep_usb_wake_name',
            'Keep head unit awake while parked');
        swapKeepUsbText(keepUsbDesc, 'surveillance.keep_usb_wake_desc',
            'Asks the head unit\'s processor and Wi-Fi to stay awake after the car is '
                + 'switched off. The car may still put the head unit to sleep or cut power to the USB ports or SD card.');
        if (keepUsbNote) keepUsbNote.style.display = wakeOnly ? 'block' : 'none';
        // Reflect the "recording to Internal because USB power is off" notice.
        this.updateUsbPowerStorageNotice();

        // Low-power-while-parked toggle. Default OFF when the field is absent
        // (older config / opt-in feature) so the switch shows the real default.
        const lowPower = document.getElementById('survLowPowerMode');
        if (lowPower) lowPower.checked = (this.config.lowPowerWhileParked === true);

        // Parked cellular keep-alive. Default OFF when absent (opt-in feature).
        const mobileData = document.getElementById('survMobileDataKeepAlive');
        if (mobileData) mobileData.checked = (this.config.mobileDataKeepAlive === true);
        this.updateBluetoothKeepAliveUI();

        // Experimental DI5 cloud heartbeat (hidden on other camera modes).
        const di5CloudKeepAlive =
            document.getElementById('survDi5CloudKeepAlive');
        if (di5CloudKeepAlive) {
            di5CloudKeepAlive.checked =
                (this.config.di5CloudKeepAlive === true);
        }
        this.applyDi5CloudKeepAliveUI();

        // DI5 parked keep-alive lease (always visible; not tied to
        // the camera-mode selection).
        const di5ParkedKeepAlive =
            document.getElementById('survDi5ParkedKeepAlive');
        if (di5ParkedKeepAlive) {
            di5ParkedKeepAlive.checked =
                (this.config.di5ParkedKeepAlive === true);
        }
        this.applyDi5ParkedKeepAliveUI();

        // BYD100F parked Surveillance opt-in (#1911; hidden on other head units).
        this.applyByd100fParkedSentryUI();

        this.applyAssistOffUI();

        // Low-battery (HV SoC) cutoff slider. 0 renders as "Off".
        const socCutoff = document.getElementById('lowSocCutoffSlider');
        let socVal = parseInt(this.config.lowSocCutoffPercent, 10);
        if (!isFinite(socVal)) socVal = 10;
        if (socVal < 0) socVal = 0; if (socVal > 30) socVal = 30;
        if (socCutoff) socCutoff.value = socVal;
        const socCutoffLabel = document.getElementById('lowSocCutoffValue');
        if (socCutoffLabel) socCutoffLabel.textContent = (socVal === 0)
            ? (BYD.i18n.t('surveillance.low_soc_cutoff_off') || 'Off')
            : socVal + '%';

        // Environment preset — check if current values match the saved preset
        // If user customized sliders after selecting a preset, don't highlight any preset
        const savedPreset = this.config.environmentPreset;
        const presetValues = this.v2Presets[savedPreset];
        let presetMatches = false;
        if (presetValues) {
            presetMatches = (
                this.config.sensitivityLevel == presetValues.sensitivityLevel &&
                this.config.detectionZone === presetValues.detectionZone &&
                this.config.loiteringTime == presetValues.loiteringTime
            );
        }
        
        document.querySelectorAll('#envPresetBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', presetMatches && btn.dataset.value === savedPreset));
        const customBtn = document.getElementById('envPresetCustom');
        if (!presetMatches) {
            if (customBtn) customBtn.classList.add('active');
        } else {
            if (customBtn) customBtn.classList.remove('active');
        }
        var _eh = document.getElementById('envPresetHint');
        if (_eh) {
            if (presetMatches) {
                _eh.setAttribute('data-i18n', 'surveillance.env_hint.' + savedPreset);
                _eh.textContent = this.v2EnvPresetHint(savedPreset) || '';
            } else {
                _eh.setAttribute('data-i18n', 'surveillance.custom_config');
                _eh.textContent = BYD.i18n.t('surveillance.custom_config');
            }
        }

        // Sensitivity
        const sensSlider = document.getElementById('v2SensitivitySlider');
        if (sensSlider) sensSlider.value = this.config.sensitivityLevel;
        const sensValue = document.getElementById('v2SensitivityValue');
        if (sensValue) {
            sensValue.setAttribute('data-i18n', 'surveillance.v2_sens_label.' + this.config.sensitivityLevel);
            sensValue.textContent = this.v2SensLabel(this.config.sensitivityLevel) || this.config.sensitivityLevel;
        }
        var _sh = document.getElementById('v2SensitivityHint');
        if (_sh) {
            _sh.setAttribute('data-i18n', 'surveillance.v2_sens_hint.' + this.config.sensitivityLevel);
            _sh.textContent = this.v2SensHint(this.config.sensitivityLevel) || '';
        }

        // Detection zone
        document.querySelectorAll('#detectionZoneBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === this.config.detectionZone));
        var _dh = document.getElementById('detectionZoneHint');
        if (_dh) {
            _dh.setAttribute('data-i18n', 'surveillance.zone_hint.' + this.config.detectionZone);
            _dh.textContent = this.v2DetectionZoneHint(this.config.detectionZone) || '';
        }

        // Loitering time
        const loiterSlider = document.getElementById('loiteringTimeSlider');
        if (loiterSlider) loiterSlider.value = this.config.loiteringTime;
        const loiterValue = document.getElementById('loiteringTimeValue');
        if (loiterValue) loiterValue.textContent = this.config.loiteringTime + BYD.units.secondSuffix(true);

        // Approach trigger (0 = Off)
        if (this.config.approachTrigger !== undefined) {
            const apSlider = document.getElementById('approachTriggerSlider');
            if (apSlider) apSlider.value = this.config.approachTrigger;
            const apValue = document.getElementById('approachTriggerValue');
            if (apValue) apValue.textContent = (this.config.approachTrigger === 0)
                ? (BYD.i18n.t('surveillance.approach_off') || 'Off')
                : this.config.approachTrigger + BYD.units.secondSuffix(true);
        }

        // Critical dwell (0 = Instant)
        if (this.config.criticalDwell !== undefined) {
            const cdSlider = document.getElementById('criticalDwellSlider');
            if (cdSlider) cdSlider.value = this.config.criticalDwell;
            const cdValue = document.getElementById('criticalDwellValue');
            if (cdValue) cdValue.textContent = (this.config.criticalDwell === 0)
                ? (BYD.i18n.t('surveillance.critical_dwell_instant') || 'Instant')
                : this.config.criticalDwell + BYD.units.secondSuffix(true);
        }

        // Shadow filter
        const shadowSelect = document.getElementById('shadowFilterSelect');
        if (shadowSelect && this.config.shadowFilter !== undefined) {
            shadowSelect.value = this.config.shadowFilter;
        }
        const shadowHint = document.getElementById('shadowFilterHint');
        if (shadowHint && this.config.shadowFilter !== undefined) {
            shadowHint.setAttribute('data-i18n', 'surveillance.shadow_hint.' + this.config.shadowFilter);
            shadowHint.textContent = BYD.i18n.t('surveillance.shadow_hint.' + this.config.shadowFilter) || '';
        }

        // Camera toggles
        const cf = document.getElementById('v2CameraFront');
        if (cf) cf.checked = this.config.cameraFront;
        const cr = document.getElementById('v2CameraRight');
        if (cr) cr.checked = this.config.cameraRight;
        const cl = document.getElementById('v2CameraLeft');
        if (cl) cl.checked = this.config.cameraLeft;
        const cb = document.getElementById('v2CameraRear');
        if (cb) cb.checked = this.config.cameraRear;

        // Side-cam Boost — derived from quadrantOverrides[Q1] / [Q3]. We
        // treat "boost enabled" as: both side quadrants share an override.
        // If the user customized just one side via API, fall back to that
        // quadrant's value to stay consistent.
        const ov = this.config.quadrantOverrides || {};
        const q1 = ov.Q1 || {};
        const q3 = ov.Q3 || {};
        const boostOn = !!(q1.sensitivityLevel || q3.sensitivityLevel || q1.detectionZone || q3.detectionZone);
        const boostBox = document.getElementById('sideCamBoostEnabled');
        const boostCtl = document.getElementById('sideCamBoostControls');
        if (boostBox) boostBox.checked = boostOn;
        if (boostCtl) boostCtl.style.display = boostOn ? '' : 'none';
        const sideSens = (q1.sensitivityLevel || q3.sensitivityLevel || 4);
        const sideZone = (q1.detectionZone || q3.detectionZone || 'extended');
        const sSlider = document.getElementById('sideCamSensSlider');
        if (sSlider) sSlider.value = sideSens;
        const sValue = document.getElementById('sideCamSensValue');
        if (sValue) {
            sValue.setAttribute('data-i18n', 'surveillance.v2_sens_label.' + sideSens);
            sValue.textContent = this.v2SensLabel(sideSens) || sideSens;
        }
        document.querySelectorAll('#sideCamZoneBtns .btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === sideZone));

        // Developer toggles
        const hm = document.getElementById('v2MotionHeatmap');
        if (hm) hm.checked = this.config.motionHeatmap;
        const fd = document.getElementById('v2FilterDebugLog');
        if (fd) fd.checked = this.config.filterDebugLog;

        // Paint a checkbox + force the adjacent .toggle-slider to re-evaluate
        // its `:checked + .toggle-slider` style. Plain `el.checked = true`
        // sets the property correctly but Chrome 58 WebView may not
        // invalidate the sibling slider's style until the element is
        // interacted with — slider stays in OFF position even though the
        // underlying checkbox is checked. Flip-reflow-restore forces the
        // style recompute. Harmless on every other engine.
        const setToggle = (el, want) => {
            if (!el) return;
            const slider = el.parentNode && el.parentNode.querySelector('.toggle-slider');
            el.checked = !want;
            if (slider) { void slider.offsetHeight; }
            el.checked = !!want;
        };

        // Discard non-actor recordings (detection tab) — user-facing toggle,
        // so use setToggle for the Chrome-58 slider repaint (the developer
        // toggles above can stay plain).
        setToggle(document.getElementById('v2MotionSalience'),
                  !!this.config.motionSalienceEnabled);
        setToggle(document.getElementById('v2DiscardEmptyMotion'),
                  !!this.config.discardEmptyBrightMotionEvents);
        setToggle(document.getElementById('v2DiscardEmptyMotionNight'),
                  !!this.config.discardEmptyMotionAtNight);
        this._syncNightDiscardEnabled();

        // Telegram start-ping opt-in
        setToggle(document.getElementById('v2TelegramSendStartPing'),
                  !!this.config.telegramSendStartPing);

        // Per-tier Telegram filter — null-coalesce to the documented defaults
        // so configs saved before these fields existed render correctly
        // (notices off, alerts on, critical on).
        setToggle(document.getElementById('v2TelegramNotices'),
                  this.config.telegramNotices === true);
        setToggle(document.getElementById('v2TelegramAlerts'),
                  this.config.telegramAlerts !== false);
        setToggle(document.getElementById('v2TelegramCritical'),
                  this.config.telegramCritical !== false);
        
        // Object detection checkboxes
        const dp = document.getElementById('detectPerson');
        if (dp) dp.checked = this.config.detectPerson;
        const dc = document.getElementById('detectCar');
        if (dc) dc.checked = this.config.detectCar;
        const db = document.getElementById('detectBike');
        if (db) db.checked = this.config.detectBike;
        const da = document.getElementById('detectAnimal');
        if (da) da.checked = this.config.detectAnimal;
        this.updateCheckboxStyles();
    },

    /**
     * Per-tab field map — which `this.config` keys belong to which tab.
     * Apply uses this to build a PARTIAL body that only writes fields the
     * user could have edited on the active tab. Avoids clobbering settings
     * the user hasn't seen on this page-load.
     *
     * The keys here MUST match exactly what SurveillanceApiHandler reads on
     * POST (configJson.has(...) calls). Audited 2026-05-20 against the
     * Java handler. Storage location + limit moved to storage.html, so no
     * tab here posts /api/settings/storage.
     *
     * Side-cam boost (sideCamBoost*) is intentionally absent — those
     * controls write into `quadrantOverrides` rather than dedicated keys,
     * so the partial body only needs to ship `quadrantOverrides`.
     *
     * Safe Locations and ROI editor have their OWN endpoints
     * (/api/surveillance/safe-locations, save() on roi-schedule.js posts
     * directly with its own partial body) and are NOT routed through this
     * Apply flow. Listing them here would be a no-op since `this.config`
     * doesn't carry those keys.
     */
    _tabFieldMap: {
        general: [
            'enabled',
            'scheduleEnabled', 'scheduleRules',
            'deterrentAction', 'deterrentCooldownSeconds'
            // Screen deterrent fields (screenDeterrentEnabled / Duration /
            // Message / image) are intentionally OUT of the tab map: they
            // save immediately on change via updateScreenDeterrent + the
            // image upload endpoint, so they never participate in the
            // Apply-button dirty diff. Listing them here would cause Apply
            // to enable the moment the user toggles, even though the value
            // was already persisted.
        ],
        detection: [
            'environmentPreset',
            'sensitivityLevel', 'detectionZone',
            'loiteringTime', 'approachTrigger', 'criticalDwell', 'shadowFilter',
            'cameraFront', 'cameraRight', 'cameraLeft', 'cameraRear',
            'quadrantOverrides',
            'detectPerson', 'detectCar', 'detectBike', 'detectAnimal',
            'aiConfidence', 'minObjectSize',
            'flashImmunity',
            // Folded in from the (removed) Advanced tab — these motion-
            // detection diagnostics belong with detection.
            'motionHeatmap', 'filterDebugLog',
            'discardEmptyBrightMotionEvents', 'discardEmptyMotionAtNight',
            'motionSalienceEnabled'
        ],
        recording: [
            // Backend reads these EXACT names — preRecordSeconds (no "ing").
            // This page's quality/fps pickers drive the ACC-off SURVEILLANCE
            // knobs (surveillanceQuality + surveillanceCameraFps), INDEPENDENT
            // of the dashcam page's ACC-on recordingQuality/cameraFps. The
            // applySettings() recording branch POSTs them to
            // /api/settings/quality, which persists + live-applies to a running
            // parked recording with no encoder reinit.
            // recordingCodec is SHARED (device-compat, not a per-mode knob) and
            // stays on the shared key. rectifyStrength + segmentDurationMinutes
            // are likewise shared with the dashcam page (one slider each).
            'preRecordSeconds', 'postRecordSeconds',
            'surveillanceQuality', 'recordingCodec', 'surveillanceCameraFps',
            'rectifyStrength',
            // Shared clip duration — same recording.segmentDurationMinutes key
            // the dashcam page writes; saving here also changes that axis.
            'segmentDurationMinutes'
        ],
        oem: [
            // OEM tab is a sentinel — applySettings() branches off to
            // /api/oem-dashcam/config when the active tab is `oem`. The
            // dirty diff still has to compare _something_, so we list the
            // mirrored config field that setOemSurveillanceMode() updates
            // on `this.config`.
            'oemSurveillanceMode'
        ]
    },

    /**
     * Look up the tab the user is currently viewing. The bottom-tabs script
     * (shared/app-tabs.js?v=3) persists the active tab to localStorage; we read
     * that so a partial save targets the visible tab even after the user
     * switches across tabs without reloading.
     */
    _activeTabId: function () {
        try {
            var path = window.location.pathname || '';
            var idx = path.lastIndexOf('/');
            var page = idx >= 0 ? path.substring(idx + 1) : (path || 'index');
            var stored = window.localStorage.getItem('ot-active-tab-' + page);
            // A saved tab that no longer exists (the old Storage tab) falls
            // through to the pill app-tabs.js actually shows.
            if (stored && this._tabFieldMap[stored]) return stored;
        } catch (e) {}
        // Fall back to the visible bottom-tab pill.
        var visible = document.querySelector('.bottom-tab.is-active');
        if (visible) return visible.getAttribute('data-tab-target') || 'general';
        return 'general';
    },

    // The new interface lays every tab of this page out at once (app-tabs.js, data-ot-flat-simple).
    _flatSimple: function () {
        const ui = document.documentElement.getAttribute('data-od-ui');
        const page = document.querySelector('.page-body[data-ot-flat-simple]');
        return !!page && (ui === 'simple' || (ui === 'advanced' && page.getAttribute('data-ot-flat-simple') === 'always'));
    },

    /** Simple card (#1944). It drives the classic controls below it, so each setting keeps one code path. */
    setSentry(on) {
        const toggle = document.getElementById('survEnabled');
        toggle.checked = on;
        this.toggleSurveillance();
        this.renderSimple();
    },

    /** What stops Sentry while parked, if anything: 'stop' and 'power' have a one-tap fix, 'cameras' has none. */
    _parkedBlock() {
        const c = this.config;
        if (c.operatingMode === 'onOnly') return 'stop';
        if (this._cameraMode === 'dilink5' && c.di5ParkedKeepAlive !== true) return 'power';
        return c.byd100fParkedSentrySupported === true && c.byd100fParkedSentry !== true ? 'cameras' : '';
    },

    fixParked() {
        if (this._parkedBlock() === 'stop') this.setOperatingMode('onAndOff');
        else this.enableDi5ParkedKeepAliveFromNotice();
    },

    /** Simple limits lights and horn to people; a trigger picked in Advanced, or people not detected, is left alone. */
    _peopleOnly() {
        const c = this.config;
        return document.documentElement.getAttribute('data-od-ui') === 'simple'
            && (c.deterrentTrigger || 'any') === 'any' && c.detectPerson !== false;
    },

    chooseDeterrent(value) {
        this.updateDeterrent(value, value !== 'silent' && this._peopleOnly() ? 'person' : null);
    },

    renderSimple() {
        const dash = document.getElementById('survDash');
        if (!dash || !this.savedConfig) return;
        const c = this.config, live = this._live || {}, places = window.SafeLocations || {};
        const $ = id => document.getElementById(id);
        // Unchanged text stays put, so a screen reader hears only real changes.
        const say = (el, text) => { if (el.textContent !== text) el.textContent = text; };
        const t = (key, vars) => BYD.i18n.t('surveillance.simple_' + key, vars);
        const on = $('survEnabled').checked;
        const block = on ? this._parkedBlock() : '';
        const paused = live.paused && places.featureEnabled !== false;
        const always = c.accOffMode === 'continuous';
        const action = c.deterrentAction || 'silent';
        dash.classList.toggle('is-on', on);
        dash.classList.toggle('is-fault', !!block);
        $('survDashOn').checked = on;
        $('survDashOn').disabled = !!this._surveillanceTogglePending;
        document.querySelectorAll('input[name="survDo"]').forEach(r => { r.disabled = false; });
        say($('survDashState'), !on ? t('state_off') : block ? t('state_blocked')
            : paused ? (live.zone ? t('state_paused', { name: live.zone }) : t('state_paused_here'))
            : live.watching ? t('state_watching')
            : always ? t('state_always') : t(c.armMode === 'power' ? 'state_power' : 'state_lock'));
        $('survFix').hidden = !block;
        if (block) say($('survFixText'), t('fix_' + block));
        $('survFixBtn').hidden = block === 'cameras';
        // Continuous recording looks for nothing, so nothing sets off the lights or horn.
        $('survWhen').hidden = !!block || always;
        say($('survWhenTitle'), t(c.deterrentTrigger === 'person' || (action === 'silent' && this._peopleOnly()) ? 'if_person' : 'if_any'));
        document.querySelectorAll('input[name="survDo"]').forEach(r => { r.checked = r.value === action; });
        $('survNeedAccount').hidden = !on || !!block || always || action === 'silent' || !!c.bydCloudEnabled;
        say($('survSimpleToday'), this._todayCount == null ? '' : BYD.i18n.t('recording.simple_today', { n: this._todayCount }));
        const storage = { INTERNAL: 'events.storage_internal', SD_CARD: 'events.storage_sd_card', USB: 'events.storage_usb' }[c.surveillanceStorageType];
        say($('survSimpleStorage'), storage ? BYD.i18n.t(storage) : '');
    },

    applySettings() {
        return this._enqueueWrite(() => this._applySettingsNow());
    },

    async _applySettingsNow() {
        const btn = document.getElementById('btnApply');
        const origText = btn.innerHTML;
        btn.innerHTML = '<span class="r-btn-spinner" aria-hidden="true"></span>' + BYD.i18n.t('surveillance.saving');
        btn.disabled = true;

        try {
            // The one-page layout shows every tab, so Apply saves each dirty one, not just the remembered tab.
            const flat = this._flatSimple();
            const dirty = this._tabDirty();
            const tabs = flat ? Object.keys(dirty).filter(t => dirty[t]) : [this._activeTabId()];
            // Values as of the tap: an edit made while the requests below run is not marked saved.
            const sent = JSON.parse(JSON.stringify(this.config));
            // General and Detection share the surveillance config writer below.
            const fields = [].concat(...tabs.filter(t => t !== 'oem' && t !== 'recording')
                .map(t => this._tabFieldMap[t] || []));
            // Storage location + limit are saved on storage.html; every tab here
            // writes its own endpoint only.
            if (tabs.indexOf('oem') >= 0) {
                // OEM tab — write the chosen OEM surveillance mode through
                // the dedicated endpoint. recording.html owns the OEM
                // telemetry burn-in toggle; this page only flips the mode.
                let oemErr = null;
                try {
                    await this._fetchJson('/api/oem-dashcam/config', {
                        surveillanceMode: this.config.oemSurveillanceMode || 'off'
                    });
                } catch (e) {
                    oemErr = e;
                }
                // Always re-hydrate from the server — success or failure.
                // On success this paints the new state via the normal poll;
                // on failure it re-syncs the radio + savedConfig back to
                // the server's actual mode so the UI doesn't lie about a
                // value the daemon refused to accept.
                if (!oemErr && (this.config.oemSurveillanceMode || 'off') !== 'off') {
                    this._pollOemDashcamUntilSettled();
                } else {
                    try { await this.loadOemDashcam(); } catch (_) {}
                }
                if (oemErr) throw oemErr;
            }
            if (tabs.indexOf('recording') >= 0) {
                // Recording tab — quality/codec/fps belong to the shared
                // /api/settings/quality endpoint; pre/post-record buffers
                // remain on the surveillance config writer. Sequential
                // POSTs with per-endpoint savedConfig commit so a partial
                // failure (e.g. /api/settings/quality 500 while
                // /api/surveillance/config would have succeeded) leaves
                // the dirty diff accurate: the half that DID land migrates
                // into savedConfig; the half that failed stays dirty so
                // the Apply button correctly reflects "still has unsaved
                // changes". Without this, parallel posts could promote
                // savedConfig optimistically and leave divergent state
                // with no recovery short of a full reload.
                const qualityKeys = ['surveillanceQuality', 'recordingCodec', 'surveillanceCameraFps',
                    'segmentDurationMinutes'];
                const survKeys = ['preRecordSeconds', 'postRecordSeconds'];
                const committed = {};
                let firstError = null;
                // Only changed values are sent, as the General/Detection writer below does: codec, clip
                // length and lens correction are shared with the dashcam page, so resending them would
                // overwrite a change made there (or on another device) since this page loaded.
                const changed = k => !this.savedConfig
                    || JSON.stringify(this.config[k]) !== JSON.stringify(this.savedConfig[k]);
                const pick = keys => keys.filter(changed).reduce((body, k) => {
                    body[k] = this.config[k];
                    return body;
                }, {});
                // ACC-off surveillance quality/fps (live-applied to a parked recording) plus the codec and
                // clip length shared with the dashcam page; the endpoint only touches the fields it gets.
                const qBody = pick(qualityKeys);
                const sBody = pick(survKeys);

                if (Object.keys(qBody).length) try {
                    const qData = await this._fetchJson('/api/settings/quality', qBody);
                    const rejected = (qData.rejected || []).map(r => r.field);
                    Object.keys(qBody).forEach(k => {
                        if (rejected.indexOf(k) === -1) committed[k] = true;
                    });
                    if (rejected.length) {
                        console.warn('Quality fields rejected: ' + rejected.join(', '));
                        // Name the settings as this page labels them.
                        const labels = { surveillanceQuality: 'surveillance.recording_quality',
                            recordingCodec: 'recording.codec', surveillanceCameraFps: 'surveillance.camera_fps',
                            segmentDurationMinutes: 'recording.clip_duration' };
                        throw new Error(rejected.map(f => labels[f] ? this._survT(labels[f], f) : f).join(', '));
                    }
                } catch (e) {
                    firstError = e;
                }
                if (Object.keys(sBody).length) try {
                    await this._fetchJson('/api/surveillance/config', sBody);
                    Object.keys(sBody).forEach(k => { committed[k] = true; });
                } catch (e) {
                    if (firstError == null) firstError = e;
                }
                // rectifyStrength lives in unified-config recording.* (shared
                // with the dashcam page slider). Persist via /api/settings/unified
                // so the live listener fires and any reload of the recording
                // page reads the same value.
                var rs = this.config.rectifyStrength;
                if (changed('rectifyStrength')) try {
                    rs = (typeof this.config.rectifyStrength === 'number')
                        ? this.config.rectifyStrength : 0;
                    if (rs < 0) rs = 0; if (rs > 100) rs = 100;
                    await this._fetchJson('/api/settings/unified', {
                        section: 'recording',
                        data: { rectifyStrength: rs }
                    });
                    committed['rectifyStrength'] = true;
                } catch (e) {
                    if (firstError == null) firstError = e;
                }

                // Promote only the keys whose POST succeeded. Stamp the
                // saved baseline directly so subsequent _tabDirty() runs
                // see the failed-half still dirty. The blanket
                // `savedConfig = JSON.parse(JSON.stringify(config))` below
                // would clobber the dirty signal — skip it for this branch
                // and short-circuit by re-throwing if we had any failure.
                if (!this.savedConfig) this.savedConfig = {};
                // The value sent, not the current one: an edit made while saving stays unsaved.
                const sentValues = Object.assign({ rectifyStrength: rs }, qBody, sBody);
                Object.keys(committed).forEach(k => {
                    this.savedConfig[k] = sentValues[k];
                });
                if (qualityKeys.some(k => committed[k])) this.refetchQualityOptions();
                if (firstError) throw firstError;
                // Mark this branch as having handled savedConfig so the
                // generic "savedConfig = clone(config)" below doesn't
                // overwrite our partial commit.
                this._skipSavedConfigSnapshot = true;
            }
            if (fields.length) {
                // Build a partial body containing only the active tab's DIRTY
                // fields (config differs from the savedConfig baseline). The
                // daemon's surveillance config endpoint is a partial-merge
                // writer, so omitted keys retain their prior values. Sending
                // only dirty keys (not the whole tab) prevents a stale client
                // — or a silent mis-tap on an unrelated control — from riding
                // along with an Apply and clobbering flags the user never
                // touched (on-car incident: an Apply carried all four detect*
                // classes false alongside a preset change, disabling AI for
                // 14 minutes). Fall back to sending the field when there is no
                // baseline to diff against (savedConfig missing the key).
                const partial = {};
                for (let i = 0; i < fields.length; i++) {
                    const key = fields[i];
                    if (this.config[key] === undefined) continue;
                    const baseline = this.savedConfig ? this.savedConfig[key] : undefined;
                    if (baseline !== undefined &&
                        JSON.stringify(this.config[key]) === JSON.stringify(baseline)) {
                        continue; // unchanged — let the daemon keep its value
                    }
                    partial[key] = this.config[key];
                }
                let configResp = await this._postRequest('/api/surveillance/config', partial);
                let configData = await this._readJsonReply(configResp);
                if (!configResp.ok) throw new Error(this._replyErrorText(configResp, configData));
                // Daemon guard: a save whose RESULT would disable every object
                // class is rejected with code=all_classes_off (HTTP 200,
                // success:false). Ask the user to confirm via the themed
                // dialog; on confirm, retry the same body with the explicit
                // override flag. Fail SAFE when the modal helper is missing
                // (core.js not loaded): do NOT auto-confirm — surface the
                // rejection, mirroring the keep-USB consent pattern.
                if (configData && configData.success === false &&
                        configData.code === 'all_classes_off') {
                    const t = (BYD.i18n && BYD.i18n.t) ? BYD.i18n.t.bind(BYD.i18n) : null;
                    let confirmed = false;
                    if (BYD.utils && BYD.utils.confirmDialog) {
                        confirmed = await BYD.utils.confirmDialog({
                            title: (t && t('surveillance.confirm_disable_all_classes_title'))
                                || 'Disable all object classes?',
                            body: (t && t('surveillance.confirm_disable_all_classes'))
                                || 'AI detection turns off entirely: events only trigger on raw motion and are rate-limited. Real events may be missed.',
                            confirmLabel: (t && t('surveillance.confirm_disable_all_classes_ok'))
                                || 'Disable anyway',
                            cancelLabel: (t && t('common.cancel')) || 'Cancel',
                            danger: true
                        });
                    }
                    if (!confirmed) {
                        throw new Error(configData.error || 'all object classes would be disabled');
                    }
                    partial.confirmDisableAllClasses = true;
                    configResp = await this._postRequest('/api/surveillance/config', partial);
                    configData = await this._readJsonReply(configResp);
                    if (!configResp.ok) throw new Error(this._replyErrorText(configResp, configData));
                }
                if (!configData || configData.success !== true) {
                    throw new Error(this._replyErrorText(configResp, configData));
                }
            }

            // Recording-tab branch handles per-key savedConfig promotion
            // already; skip the blanket snapshot so a partial failure
            // doesn't get overwritten with a clean copy. Flat Simple only
            // gets here once every dirty tab saved, so it snapshots all.
            if (flat || !this._skipSavedConfigSnapshot) {
                // Only the tabs sent become saved: another tab's pending edit keeps its old baseline
                // (and stays unsaved) instead of being marked saved without being sent.
                const prev = this.savedConfig || {}, next = JSON.parse(JSON.stringify(sent));
                Object.keys(this._tabFieldMap).forEach(t => {
                    if (tabs.indexOf(t) >= 0) return;
                    (this._tabFieldMap[t] || []).forEach(k => {
                        if (k in prev) next[k] = JSON.parse(JSON.stringify(prev[k])); else delete next[k];
                    });
                });
                this.savedConfig = next;
            }
            this._skipSavedConfigSnapshot = false;
            this.hasUnsavedChanges = false;
            this.markChanged();
            this.reportCustomized();
            // Re-render so the "saved → pending" arrow disappears now that
            // savedConfig caught up to config.
            this.renderActiveEstimate();

            // Refresh the sentry event count after saving.
            setTimeout(() => this.loadTodayCount(), 1000);

            const msg = BYD.i18n.t('surveillance.settings_applied');

            btn.innerHTML = BYD.i18n.t('surveillance.saved_check');
            setTimeout(() => { btn.innerHTML = origText; }, 1500);

            if (BYD.utils && BYD.utils.toast) BYD.utils.toast(msg, 'success');
        } catch (e) {
            console.error('applySettings error:', e);
            // Flat Simple can fail on a later tab after Recording set this.
            this._skipSavedConfigSnapshot = false;
            btn.innerHTML = origText;
            btn.disabled = false;
            if (BYD.utils && BYD.utils.toast) BYD.utils.toast(BYD.i18n.t('surveillance.save_failed', {error: e.message || BYD.i18n.t('errors.generic')}), 'error');
        }
    },

    /**
     * Lightweight init for pages that only mount the Telegram delivery
     * controls (notifications.html). Loads the surveillance config, paints
     * the Telegram checkboxes via updateUI(), and refreshes the bot-paired
     * availability state. Every DOM read inside updateUI() is null-guarded
     * so missing controls (sensitivity slider, env preset, ROI editor, …)
     * are skipped without warnings.
     */
    async initTelegramOnly() {
        if (!await this.loadConfig()) return false;
        // Snapshot savedConfig so _persistTelegramFields' dirty-tracking +
        // failure-revert path has something to compare against. Without
        // this snapshot, prev[k] is undefined for every field on the
        // notifications page, which makes the failure path unable to
        // revert to a known-good value (it skips the revert entirely
        // because of `if (prev[k] !== undefined)`). Mirrors what the
        // full init() path on surveillance.html does.
        this.savedConfig = JSON.parse(JSON.stringify(this.config));
        this.updateUI();
        await this.refreshTelegramAvailability();
        // Re-poll the pairing state when the user comes back to this tab —
        // a fresh bot pair done in the Telegram daemon page should un-grey
        // the toggles without a manual reload.
        document.addEventListener('visibilitychange', () => {
            if (document.visibilityState === 'visible') {
                this.refreshTelegramAvailability();
            }
        });
        return true;
    },

    /**
     * Lightweight init for pages that only need the heatmap overlay (e.g., live view).
     * Loads config and starts heatmap if enabled, without touching surveillance UI elements.
     */
    async initHeatmapOnly() {
        await this.loadConfig();

        // Auto-start heatmap if enabled in config and video display area exists
        if (this.config.motionHeatmap) {
            this.startHeatmap();
        }

        // Handle page visibility for heatmap
        document.addEventListener('visibilitychange', () => {
            if (document.visibilityState === 'hidden' && this._heatmapInterval) {
                this.stopHeatmap();
                this._heatmapWasRunning = true;
            }
            if (document.visibilityState === 'visible' && this._heatmapWasRunning) {
                this._heatmapWasRunning = false;
                if (this.config.motionHeatmap) {
                    this.startHeatmap();
                }
            }
        });

        // Periodically check if heatmap config changed (e.g., toggled from surveillance page)
        setInterval(async () => {
            try {
                const resp = await fetch('/api/surveillance/config');
                const data = await resp.json();
                if (data.success && data.config) {
                    const newHeatmap = data.config.motionHeatmap || false;
                    if (newHeatmap && !this._heatmapInterval) {
                        this.config.motionHeatmap = true;
                        this.startHeatmap();
                    } else if (!newHeatmap && this._heatmapInterval) {
                        this.config.motionHeatmap = false;
                        this.stopHeatmap();
                    }
                }
            } catch (e) { /* ignore */ }
        }, 5000);
    },

    /**
     * Update surveillance-specific UI from status (called by core.js)
     */
    updateFromStatus(status) {
        this.syncBluetoothKeepAlive(status.bluetoothKeepAlive);
        this._live = { watching: status.gpuSurveillance === true, paused: !!(status.safeZoneSuppressed || status.inSafeZone), zone: status.safeZoneName };
        this.renderSimple();
        const survState = document.getElementById('survState');
        if (survState) {
            if (status.byd100fParkedSentryBlocked === true) {
                // BYD100F (#1911): parked, Surveillance on, camera held closed (no opt-in).
                survState.textContent = BYD.i18n.t('surveillance.state_byd100f_parked_unavailable');
                survState.style.color = 'var(--brand-secondary)';
            } else if (status.safeZoneSuppressed || status.inSafeZone) {
                survState.textContent = status.safeZoneName
                    ? BYD.i18n.t('surveillance.state_safe_zone_named', {name: status.safeZoneName})
                    : BYD.i18n.t('surveillance.state_safe_zone');
                survState.style.color = 'var(--brand-secondary)';
            } else {
                survState.textContent = status.gpuSurveillance
                    ? BYD.i18n.t('surveillance.state_active')
                    : BYD.i18n.t('common.idle');
                survState.style.color = '';
            }
        }
        
        // Don't touch the enabled toggle from status — gpuSurveillance is runtime state,
        // not the user's preference. Surveillance can be enabled (preference=true) but not
        // active (gpuSurveillance=false) when ACC is ON. The toggle reflects the preference,
        // which is loaded from the config API, not from status.
    },

    // ── Deterrent Action ────────────────────────────────────────────────

    /** trigger, when given, is saved with the action: lights and horn never run on the trigger being replaced. */
    updateDeterrent(value, trigger) {
        const change = { deterrentAction: value };
        if (trigger) change.deterrentTrigger = trigger;
        const previous = { deterrentAction: this.config.deterrentAction || 'silent', deterrentTrigger: this.config.deterrentTrigger || 'any' };
        const writeVersion = this._nextImmediateWrite('deterrentAction');
        Object.assign(this.config, change);
        this.updateDeterrentUI();
        // Save immediately (deterrent is independent of the Apply button)
        this._writeJson('/api/surveillance/config', change)
            .then(() => {
                if (this.savedConfig) Object.assign(this.savedConfig, change);
                if (!this._isLatestImmediateWrite('deterrentAction', writeVersion)) return;
                Object.assign(this.config, change);
                this.updateDeterrentUI();
                this.markChanged();
            }).catch(e => {
                // A later write of the action alone must not leave this trigger shown as saved.
                if (trigger && this.config.deterrentTrigger === trigger) {
                    this.config.deterrentTrigger = (this.savedConfig && this.savedConfig.deterrentTrigger) || previous.deterrentTrigger;
                    this.updateDeterrentUI();
                }
                if (!this._isLatestImmediateWrite('deterrentAction', writeVersion)) return;
                Object.keys(change).forEach(k => {
                    this.config[k] = (this.savedConfig && this.savedConfig[k]) || previous[k];
                });
                this.updateDeterrentUI();
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(
                        (e && e.message) || this._survT('surveillance.deterrent_action_save_failed',
                            'Could not save deterrent action'),
                        'error');
                }
            });
    },

    // Which confirmed classes may fire the lights/horn. 'any' keeps the original
    // behaviour; the others wait until detection has confirmed a class this event.
    updateDeterrentTrigger(value) {
        const previous = this.config.deterrentTrigger || 'any';
        const writeVersion = this._nextImmediateWrite('deterrentTrigger');
        this.config.deterrentTrigger = value;
        this.updateDeterrentUI();
        this._writeJson('/api/surveillance/config', { deterrentTrigger: value })
            .then(() => {
                if (this.savedConfig) this.savedConfig.deterrentTrigger = value;
                if (!this._isLatestImmediateWrite('deterrentTrigger', writeVersion)) return;
                this.config.deterrentTrigger = value;
                this.updateDeterrentUI();
            }).catch(e => {
                if (!this._isLatestImmediateWrite('deterrentTrigger', writeVersion)) return;
                this.config.deterrentTrigger = this.savedConfig
                        && this.savedConfig.deterrentTrigger
                    ? this.savedConfig.deterrentTrigger : previous;
                this.updateDeterrentUI();
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(
                        (e && e.message) || this._survT('surveillance.deterrent_trigger_save_failed',
                            'Could not save deterrent trigger'),
                        'error');
                }
            });
    },

    // How close motion must be before the lights/horn fire. 'follow' keeps the detection zone's reach.
    updateDeterrentZone(value) {
        if (['follow', 'close', 'normal', 'extended'].indexOf(value) < 0) return;
        const previous = this.config.deterrentZone || 'follow';
        const writeVersion = this._nextImmediateWrite('deterrentZone');
        this.config.deterrentZone = value;
        this.updateDeterrentUI();
        this._writeJson('/api/surveillance/config', { deterrentZone: value })
            .then(() => {
                if (this.savedConfig) this.savedConfig.deterrentZone = value;
                if (!this._isLatestImmediateWrite('deterrentZone', writeVersion)) return;
                this.config.deterrentZone = value;
                this.updateDeterrentUI();
            }).catch(e => {
                if (!this._isLatestImmediateWrite('deterrentZone', writeVersion)) return;
                this.config.deterrentZone = this.savedConfig
                        && this.savedConfig.deterrentZone
                    ? this.savedConfig.deterrentZone : previous;
                this.updateDeterrentUI();
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(
                        (e && e.message) || this._survT('surveillance.deterrent_zone_save_failed',
                            'Could not save deterrent zone'),
                        'error');
                }
            });
    },

    // Deterrent hours: minutes since local midnight. Saves immediately, like the trigger.
    updateDeterrentSchedule() {
        const toMinutes = (id, fallback) => {
            const el = document.getElementById(id);
            const m = el && /^(\d{1,2}):(\d{2})/.exec(el.value || '');
            if (!m) return fallback;
            const h = parseInt(m[1], 10), min = parseInt(m[2], 10);
            return (h >= 0 && h <= 23 && min >= 0 && min <= 59) ? h * 60 + min : fallback;
        };
        const toggle = document.getElementById('deterrentScheduleEnabled');
        const previous = {
            deterrentScheduleEnabled: this.config.deterrentScheduleEnabled === true,
            deterrentScheduleStartMin: this.config.deterrentScheduleStartMin,
            deterrentScheduleEndMin: this.config.deterrentScheduleEndMin
        };
        const next = {
            deterrentScheduleEnabled: !!(toggle && toggle.checked),
            deterrentScheduleStartMin: toMinutes('deterrentScheduleStart', 1200),
            deterrentScheduleEndMin: toMinutes('deterrentScheduleEnd', 360)
        };
        const writeVersion = this._nextImmediateWrite('deterrentSchedule');
        Object.keys(next).forEach(k => { this.config[k] = next[k]; });
        this.updateDeterrentUI();
        this._writeJson('/api/surveillance/config', next)
            .then(() => {
                if (this.savedConfig) Object.keys(next).forEach(k => { this.savedConfig[k] = next[k]; });
                if (!this._isLatestImmediateWrite('deterrentSchedule', writeVersion)) return;
                this.updateDeterrentUI();
            }).catch(e => {
                if (!this._isLatestImmediateWrite('deterrentSchedule', writeVersion)) return;
                Object.keys(previous).forEach(k => {
                    this.config[k] = this.savedConfig && k in this.savedConfig
                        ? this.savedConfig[k] : previous[k];
                });
                this.updateDeterrentUI();
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(
                        (e && e.message) || this._survT('surveillance.deterrent_hours_save_failed',
                            'Could not save deterrent hours'),
                        'error');
                }
            });
    },

    // Parked impact watch (opt-in). Saves immediately, like the deterrent settings.
    updateImpact(field, value) {
        if (field !== 'impactDetection' && field !== 'impactSensitivity'
                && field !== 'impactDeterrentAction') return;
        if (field === 'impactDeterrentAction'
                && ['silent', 'flash_lights', 'find_car'].indexOf(value) < 0) return;
        const previous = this.config[field];
        const writeVersion = this._nextImmediateWrite(field);
        this.config[field] = value;
        this.updateImpactUI();
        const payload = {};
        payload[field] = value;
        this._writeJson('/api/surveillance/config', payload)
            .then(() => {
                if (this.savedConfig) this.savedConfig[field] = value;
                if (!this._isLatestImmediateWrite(field, writeVersion)) return;
                this.config[field] = value;
                this.updateImpactUI();
            }).catch(e => {
                if (!this._isLatestImmediateWrite(field, writeVersion)) return;
                this.config[field] = this.savedConfig && field in this.savedConfig
                    ? this.savedConfig[field] : previous;
                this.updateImpactUI();
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(
                        (e && e.message) || this._survT('surveillance.impact_save_failed',
                            'Could not save impact detection'),
                        'error');
                }
            });
    },

    async refreshImpactSensorStatus() {
        const target = document.getElementById('impactSensorStatus');
        if (!target) return;
        const disabled = () => this._survT('surveillance.impact_status_disabled', 'Disabled');
        if (this.config.impactDetection !== true) {
            target.textContent = disabled();
            return;
        }
        try {
            const response = await fetch('/api/surveillance/impact/status', { cache: 'no-store' });
            const data = await response.json();
            if (!data.success || !data.status) throw new Error('status unavailable');
            if (this.config.impactDetection !== true) {
                target.textContent = disabled();
                return;
            }
            const status = data.status;
            const fallbacks = {
                registered: 'Sensor listener registered; waiting for sample confirmation',
                sampling: 'Receiving accelerometer samples',
                unavailable: 'No usable accelerometer is available',
                stale: 'No recent sensor heartbeat — parked sensor may be asleep',
                inactive: 'Not active (vehicle is not in the parked Sentry watch window)',
                waiting: 'Waiting for sensor service'
            };
            const label = fallbacks[status.state]
                ? this._survT('surveillance.impact_status_' + status.state, fallbacks[status.state])
                : this._survT('surveillance.impact_status_unknown', 'Status unknown');
            const samples = status.samples > 0
                ? ' · ' + this._survT('surveillance.impact_status_samples', status.samples + ' samples/15s', { n: status.samples })
                : '';
            target.textContent = label + (status.sensor ? ' · ' + status.sensor : '') + samples;
        } catch (_) {
            target.textContent = this._survT('surveillance.impact_status_error',
                'Status unavailable — the sensor service is not reporting');
        }
    },

    updateImpactUI() {
        const enabled = this.config.impactDetection === true;
        const toggle = document.getElementById('impactDetection');
        if (toggle) toggle.checked = enabled;
        const row = document.getElementById('impactSensitivityRow');
        if (row) row.style.display = enabled ? '' : 'none';
        const select = document.getElementById('impactSensitivity');
        if (select) select.value = this.config.impactSensitivity || 'medium';
        const action = this.config.impactDeterrentAction || 'silent';
        const actionRow = document.getElementById('impactDeterrentRow');
        if (actionRow) actionRow.style.display = enabled ? '' : 'none';
        const actionSelect = document.getElementById('impactDeterrentAction');
        if (actionSelect) actionSelect.value = action;
        const warning = document.getElementById('impactDeterrentWarning');
        if (warning) {
            warning.style.display = enabled && action !== 'silent' && !this.config.bydCloudEnabled
                ? 'block' : 'none';
        }
        this.refreshImpactSensorStatus();
    },

    updateDeterrentUI() {
        this.updateImpactUI();
        const action = this.config.deterrentAction || 'silent';
        const select = document.getElementById('deterrentAction');
        if (select) select.value = action;
        const triggerRow = document.getElementById('deterrentTriggerRow');
        if (triggerRow) triggerRow.style.display = action === 'silent' ? 'none' : '';
        const triggerSelect = document.getElementById('deterrentTrigger');
        if (triggerSelect) triggerSelect.value = this.config.deterrentTrigger || 'any';
        const zoneRow = document.getElementById('deterrentZoneRow');
        if (zoneRow) zoneRow.style.display = action === 'silent' ? 'none' : '';
        const zoneSelect = document.getElementById('deterrentZone');
        if (zoneSelect) zoneSelect.value = this.config.deterrentZone || 'follow';
        const scheduleOn = this.config.deterrentScheduleEnabled === true;
        const scheduleRow = document.getElementById('deterrentScheduleRow');
        if (scheduleRow) scheduleRow.style.display = action === 'silent' ? 'none' : '';
        const scheduleTimesRow = document.getElementById('deterrentScheduleTimesRow');
        if (scheduleTimesRow) scheduleTimesRow.style.display = action !== 'silent' && scheduleOn ? '' : 'none';
        const scheduleToggle = document.getElementById('deterrentScheduleEnabled');
        if (scheduleToggle) scheduleToggle.checked = scheduleOn;
        const hhmm = (minutes, fallback) => {
            const v = Number.isInteger(minutes) && minutes >= 0 && minutes <= 1439 ? minutes : fallback;
            return String(Math.floor(v / 60)).padStart(2, '0') + ':' + String(v % 60).padStart(2, '0');
        };
        const scheduleStart = document.getElementById('deterrentScheduleStart');
        if (scheduleStart && document.activeElement !== scheduleStart) {
            scheduleStart.value = hhmm(this.config.deterrentScheduleStartMin, 1200);
        }
        const scheduleEnd = document.getElementById('deterrentScheduleEnd');
        if (scheduleEnd && document.activeElement !== scheduleEnd) {
            scheduleEnd.value = hhmm(this.config.deterrentScheduleEndMin, 360);
        }

        const badge = document.getElementById('deterrentBadge');
        if (badge) {
            const labels = {
                silent: BYD.i18n.t('surveillance.deterrent_silent_badge'),
                flash_lights: BYD.i18n.t('surveillance.deterrent_flash_badge'),
                find_car: BYD.i18n.t('surveillance.deterrent_horn_badge')
            };
            badge.textContent = labels[action] || BYD.i18n.t('surveillance.deterrent_silent_badge');
            badge.className = 'status-badge ' + (action === 'silent' ? 'inactive' : 'active');
        }

        // Show warning if cloud action selected but not configured
        const warning = document.getElementById('deterrentWarning');
        if (warning) {
            const needsCloud = action !== 'silent';
            const configured = this.config.bydCloudEnabled;
            warning.style.display = (needsCloud && !configured) ? 'block' : 'none';
        }

        this.updateScreenDeterrentUI();
        this.renderSimple();
    },

    // ── Screen Deterrent ───────────────────────────────────────────────────

    /**
     * Save a screen-deterrent field. Toggling enabled or duration applies
     * immediately (no Apply button), matching the cloud deterrent's UX.
     * 'message' is debounced via queueScreenDeterrentMessage to avoid one
     * POST per keystroke.
     */
    updateScreenDeterrent: function(field, value) {
        var body = {};
        var configKey = '';
        var previousValue;
        if (field === 'enabled') {
            configKey = 'screenDeterrentEnabled';
            previousValue = this.config[configKey];
            this.config.screenDeterrentEnabled = !!value;
            body.screenDeterrentEnabled = !!value;
        } else if (field === 'duration') {
            var v = parseInt(value, 10);
            if (!isFinite(v) || v < 3) v = 3;
            if (v > 30) v = 30;
            configKey = 'screenDeterrentDurationSeconds';
            previousValue = this.config[configKey];
            this.config.screenDeterrentDurationSeconds = v;
            body.screenDeterrentDurationSeconds = v;
            var label = document.getElementById('screenDeterrentDurationValue');
            if (label) label.textContent = v + BYD.units.secondSuffix(true);
        } else if (field === 'trigger' || field === 'zone') {
            var choices = field === 'trigger'
                ? ['any', 'person', 'person_or_vehicle']
                : ['follow', 'close', 'normal', 'extended'];
            if (choices.indexOf(value) < 0) return;
            configKey = field === 'trigger' ? 'screenDeterrentTrigger' : 'screenDeterrentZone';
            previousValue = this.config[configKey];
            this.config[configKey] = value;
            body[configKey] = value;
        } else if (field === 'maxSession' || field === 'cooldown') {
            var secs = this._clampScreenDeterrentLimit(field, value);
            configKey = field === 'maxSession'
                ? 'screenDeterrentMaxSessionSeconds' : 'screenDeterrentCooldownSeconds';
            previousValue = this.config[configKey];
            this.config[configKey] = secs;
            body[configKey] = secs;
        } else if (field === 'message') {
            configKey = 'screenDeterrentMessage';
            previousValue = this.config[configKey];
            this.config.screenDeterrentMessage =
                String(value || '').substring(0, 120);
            body.screenDeterrentMessage = this.config.screenDeterrentMessage;
        } else {
            return;
        }

        var self = this;
        var fieldSequences = this._screenDeterrentFieldSequences
            || (this._screenDeterrentFieldSequences = {});
        var sequence = (fieldSequences[configKey] || 0) + 1;
        fieldSequences[configKey] = sequence;
        var request = this._writeJson('/api/surveillance/config', body);

        request.then(function() {
            if (self.savedConfig) {
                self.savedConfig[configKey] = body[configKey];
            }
            if (sequence !== self._screenDeterrentFieldSequences[configKey]) return;
            self.updateScreenDeterrentUI();
            if (self.markChanged) self.markChanged();
        }).catch(function(e) {
            console.warn('Failed to save screen deterrent:', e);
            if (sequence !== self._screenDeterrentFieldSequences[configKey]) return;
            self.config[configKey] = self.savedConfig
                    && Object.prototype.hasOwnProperty.call(
                        self.savedConfig, configKey)
                ? self.savedConfig[configKey] : previousValue;
            self.updateScreenDeterrentUI();
            if (BYD.utils && BYD.utils.toast) {
                BYD.utils.toast(
                    (e && e.message) || self._survT('surveillance.screen_deterrent_save_failed',
                            'Could not save screen deterrent settings'),
                    'error');
            }
        });
    },

    /**
     * Update only the slider label as the user drags. The actual save is
     * triggered by onchange (drag end) so we don't fire one POST per
     * pointer-move event — a one-second drag would otherwise invalidate UCM
     * cache 30 times across all daemon processes.
     */
    previewScreenDeterrentDuration: function(value) {
        var v = parseInt(value, 10);
        if (!isFinite(v)) return;
        var label = document.getElementById('screenDeterrentDurationValue');
        if (label) label.textContent = v + BYD.units.secondSuffix(true);
    },

    // Label for a seconds limit slider; 0 reads as Off.
    // Longest warning: 0 (off) or 10-60 s; pause between warnings: 0-3600 s.
    _clampScreenDeterrentLimit: function(field, value) {
        var secs = parseInt(value, 10);
        if (!isFinite(secs) || secs <= 0) return 0;
        return field === 'maxSession' ? Math.max(10, Math.min(60, secs)) : Math.min(3600, secs);
    },

    screenDeterrentLimitLabel: function(seconds) {
        return seconds > 0 ? seconds + BYD.units.secondSuffix(true)
            : this._survT('surveillance.screen_deterrent_limit_off', 'Off');
    },

    previewScreenDeterrentLimit: function(field, value) {
        var v = parseInt(value, 10);
        if (!isFinite(v)) return;
        var label = document.getElementById(field === 'maxSession'
            ? 'screenDeterrentMaxSessionValue' : 'screenDeterrentCooldownValue');
        if (label) label.textContent = this.screenDeterrentLimitLabel(v);
    },

    /**
     * Low-battery (HV SoC) cutoff — label-only preview while dragging. The real
     * save fires on `onchange` (drag end) via updateLowSocCutoff so a drag
     * doesn't POST per pointer-move. 0 renders as "Off".
     */
    previewLowSocCutoff: function(value) {
        var v = parseInt(value, 10);
        if (!isFinite(v)) return;
        var label = document.getElementById('lowSocCutoffValue');
        if (label) label.textContent = (v === 0)
            ? (BYD.i18n.t('surveillance.low_soc_cutoff_off') || 'Off')
            : v + '%';
    },

    /**
     * Persist the low-battery cutoff. Saves to power.lowSocCutoffPercent (the
     * key SocCutoffMonitor reads), NOT the surveillance section — the handler
     * routes it. Immediate-save + savedConfig mirror so it stays clean against
     * the Apply-button dirty diff, mirroring updateScreenDeterrent('duration').
     */
    updateLowSocCutoff: function(value) {
        var v = parseInt(value, 10);
        if (!isFinite(v) || v < 0) v = 0;
        if (v > 30) v = 30;
        var previous = this.config.lowSocCutoffPercent;
        var writeVersion = this._nextImmediateWrite('lowSocCutoffPercent');
        this.config.lowSocCutoffPercent = v;
        var label = document.getElementById('lowSocCutoffValue');
        if (label) label.textContent = (v === 0)
            ? (BYD.i18n.t('surveillance.low_soc_cutoff_off') || 'Off')
            : v + '%';
        var self = this;
        this._writeJson('/api/surveillance/config', { lowSocCutoffPercent: v })
            .then(function() {
                if (self.savedConfig) self.savedConfig.lowSocCutoffPercent = v;
                if (!self._isLatestImmediateWrite('lowSocCutoffPercent', writeVersion)) return;
                self.config.lowSocCutoffPercent = v;
                if (self.markChanged) self.markChanged();
            }).catch(function(e) {
                if (!self._isLatestImmediateWrite('lowSocCutoffPercent', writeVersion)) return;
                var persisted = self.savedConfig
                        && typeof self.savedConfig.lowSocCutoffPercent === 'number'
                    ? self.savedConfig.lowSocCutoffPercent : previous;
                self.config.lowSocCutoffPercent = persisted;
                self.previewLowSocCutoff(persisted);
                if (self.markChanged) self.markChanged();
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(
                        (e && e.message) || self._survT('surveillance.low_soc_cutoff_save_failed',
                            'Could not save low-battery cutoff'),
                        'error');
                }
            });
    },

    queueScreenDeterrentMessage: function(value) {
        // Debounce text input — fire after 600ms idle.
        if (this._screenDeterrentMsgTimer) {
            clearTimeout(this._screenDeterrentMsgTimer);
        }
        var self = this;
        this._screenDeterrentMsgTimer = setTimeout(function() {
            self.updateScreenDeterrent('message', value);
        }, 600);
    },

    /**
     * Upload-fail UX. We use the toast system for transient errors (network,
     * server, parse) so the user can keep interacting with the page; the
     * blocking native alert() leaked the loopback origin into a system
     * dialog and broke the dark Material surface.
     */
    _uploadToastError: function(reasonKey, reasonFallback) {
        if (!(BYD.utils && BYD.utils.toast)) return;
        var t = BYD.i18n && BYD.i18n.t ? BYD.i18n.t.bind(BYD.i18n) : null;
        var headline = (t && t('surveillance.screen_deterrent_upload_failed')) || 'Upload failed';
        var detail = (t && reasonKey && t(reasonKey)) || reasonFallback || '';
        BYD.utils.toast(detail ? headline + ' — ' + detail : headline, 'error', 4500);
    },

    DETERRENT_MAX_IMAGE_BYTES: 8 * 1024 * 1024,
    DETERRENT_MAX_VIDEO_BYTES: 10 * 1024 * 1024,

    _isDeterrentVideo: function(file) {
        if (!file) return false;
        return (file.type || '').indexOf('video/') === 0
            || /\.mp4$/i.test(file.name || '');
    },

    uploadScreenDeterrentImage: function(file) {
        // Always reset the <input> value so the same file can be re-selected
        // later. Without this, picking the same image twice silently no-ops
        // because the change event doesn't fire on identical values.
        try {
            var fileInput = document.getElementById('screenDeterrentFile');
            if (fileInput) fileInput.value = '';
        } catch (_) {}

        if (!file) {
            console.warn('[deterrent] upload: no file');
            return;
        }
        console.log('[deterrent] upload start:', file.name, file.size, file.type);

        var isVideo = this._isDeterrentVideo(file);
        var maxBytes = isVideo
            ? this.DETERRENT_MAX_VIDEO_BYTES : this.DETERRENT_MAX_IMAGE_BYTES;
        if (file.size > maxBytes) {
            this._uploadToastError(
                isVideo
                    ? 'surveillance.screen_deterrent_video_too_large'
                    : 'surveillance.screen_deterrent_too_large',
                isVideo ? 'Video too large (max 10 MB)' : 'Image too large (max 8 MB)');
            return;
        }
        if (file.size === 0) {
            this._uploadToastError('surveillance.screen_deterrent_empty_file',
                                   'The selected file is empty');
            return;
        }

        var self = this;
        var reader = new FileReader();

        reader.onerror = function(e) {
            console.error('[deterrent] FileReader error:', e);
            self._uploadToastError('surveillance.screen_deterrent_read_failed',
                                   'Could not read the file');
        };

        reader.onload = function(e) {
            // result is "data:image/<type>;base64,...."
            var dataUrl = e.target.result;
            if (!dataUrl) {
                console.error('[deterrent] FileReader returned empty result');
                self._uploadToastError('surveillance.screen_deterrent_read_failed',
                                       'Could not read the file');
                return;
            }
            console.log('[deterrent] read OK, posting...', dataUrl.length, 'chars');

            // Use fetch(), NOT XMLHttpRequest. Reason: inside the in-app
            // WebView, the WebViewClient.shouldInterceptRequest path
            // (WebViewFragment.kt) only fires HTTP GETs against the daemon —
            // Android's WebResourceRequest API doesn't expose the request
            // body to the intercept callback, so an XHR POST gets silently
            // converted to a GET, the daemon returns the existing image
            // bytes (or 404), and the upload code parses them as a failed
            // JSON response → "Upload failed" toast.
            //
            // fetch() POSTs go through the INJECT_JS patch in
            // WebViewFragment.kt which routes them via
            // AndroidBridge.httpRequest — that bridge writes the body to
            // outputStream cleanly and returns the daemon's JSON.
            // External-tunnel browsers don't have AndroidBridge; their
            // fetch() goes over the network unmodified, also fine.
            fetch('/api/surveillance/screen-deterrent/image', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ filename: file.name, dataBase64: dataUrl })
            }).then(function (resp) {
                console.log('[deterrent] upload response status:', resp.status);
                if (!resp.ok) {
                    throw new Error('HTTP ' + resp.status);
                }
                return resp.json();
            }).then(function (data) {
                if (data && data.success) {
                    console.log('[deterrent] upload success:', data.path);
                    self.config.screenDeterrentImagePath = data.path;
                    self.config.screenDeterrentHasImage = true;
                    self.config.screenDeterrentAssetType = data.assetType
                        || (/\.mp4$/i.test(data.path || '') ? 'video' : 'image');
                    self.updateScreenDeterrentUI();
                    self.reportCustomized();
                    if (BYD.utils && BYD.utils.toast) {
                        var key = self.config.screenDeterrentAssetType === 'video'
                            ? 'surveillance.screen_deterrent_video_upload_ok'
                            : 'surveillance.screen_deterrent_upload_ok';
                        var tt = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key) : null;
                        BYD.utils.toast(tt || 'Asset uploaded', 'success');
                    }
                } else {
                    self._uploadToastError(null, (data && data.error) || '');
                }
            }).catch(function (err) {
                console.error('[deterrent] upload failed:', err && err.message);
                var msg = err && err.message ? err.message : '';
                if (msg.indexOf('HTTP ') === 0) {
                    self._uploadToastError(null, self._survT(
                        'surveillance.screen_deterrent_server_status',
                        'Server returned ' + msg, { status: msg }));
                } else {
                    self._uploadToastError('surveillance.screen_deterrent_network_error',
                                           msg || 'Network error');
                }
            });
        };

        try {
            reader.readAsDataURL(file);
        } catch (err) {
            console.error('[deterrent] readAsDataURL threw:', err);
            this._uploadToastError(null, err && err.message);
        }
    },

    clearScreenDeterrentImage: async function() {
        // Destructive action — themed confirm dialog matches the rest of
        // the page (white system-modal popups looked out of place against
        // the dark Material surface and leaked the loopback origin into
        // the title bar).
        var t = (BYD.i18n && BYD.i18n.t) ? BYD.i18n.t.bind(BYD.i18n) : null;
        if (BYD.utils && BYD.utils.confirmDialog) {
            var ok = await BYD.utils.confirmDialog({
                title: (t && t('surveillance.screen_deterrent_remove_title')) || 'Remove asset?',
                body: (t && t('surveillance.screen_deterrent_remove_body'))
                    || 'The deterrent will fall back to the default red screen.',
                confirmLabel: (t && t('surveillance.screen_deterrent_remove')) || 'Remove asset',
                cancelLabel: (t && t('common.cancel')) || 'Cancel',
                danger: true
            });
            if (!ok) return;
        } else if (typeof confirm === 'function') {
            // Pre-modal-helper fallback (older bundles / very early init).
            var legacy = (t && t('surveillance.screen_deterrent_remove_confirm'))
                || 'Remove the uploaded asset? This cannot be undone.';
            if (!confirm(legacy)) return;
        }
        var self = this;
        this._writeJson('/api/surveillance/config', {
            clearScreenDeterrentImage: true
        }).then(function() {
            self.config.screenDeterrentImagePath = '';
            self.config.screenDeterrentHasImage = false;
            self.config.screenDeterrentAssetType = '';
            self.updateScreenDeterrentUI();
            self.reportCustomized();
        }).catch(function(e) {
            console.warn('Failed to clear screen deterrent image:', e);
            self._uploadToastError(e && e.message ? null : 'surveillance.screen_deterrent_remove_failed',
                e && e.message ? e.message : 'Could not remove the asset');
        });
    },

    updateScreenDeterrentUI: function() {
        var enabled = !!this.config.screenDeterrentEnabled;
        var dur = parseInt(this.config.screenDeterrentDurationSeconds, 10);
        if (!isFinite(dur)) dur = 8;
        var msg = this.config.screenDeterrentMessage || '';
        var hasImage = !!this.config.screenDeterrentHasImage;
        var imagePath = this.config.screenDeterrentImagePath || '';
        var assetType = this.config.screenDeterrentAssetType
            || (/\.mp4$/i.test(imagePath) ? 'video' : (hasImage ? 'image' : ''));
        var isVideo = assetType === 'video';

        var cb = document.getElementById('screenDeterrentEnabled');
        if (cb) cb.checked = enabled;

        var slider = document.getElementById('screenDeterrentDurationSlider');
        if (slider) slider.value = dur;
        var label = document.getElementById('screenDeterrentDurationValue');
        if (label) label.textContent = dur + BYD.units.secondSuffix(true);

        var triggerSel = document.getElementById('screenDeterrentTrigger');
        if (triggerSel) triggerSel.value = this.config.screenDeterrentTrigger || 'any';
        var zoneSel = document.getElementById('screenDeterrentZone');
        if (zoneSel) zoneSel.value = this.config.screenDeterrentZone || 'follow';
        var self = this;
        [['MaxSession', 'screenDeterrentMaxSessionSeconds'],
         ['Cooldown', 'screenDeterrentCooldownSeconds']].forEach(function(pair) {
            var secs = self._clampScreenDeterrentLimit(pair[0] === 'MaxSession' ? 'maxSession' : 'cooldown', self.config[pair[1]]);
            var limitSlider = document.getElementById('screenDeterrent' + pair[0] + 'Slider');
            if (limitSlider) limitSlider.value = secs;
            var limitLabel = document.getElementById('screenDeterrent' + pair[0] + 'Value');
            if (limitLabel) limitLabel.textContent = self.screenDeterrentLimitLabel(secs);
        });

        var msgInput = document.getElementById('screenDeterrentMessage');
        if (msgInput && msgInput.value !== msg) msgInput.value = msg;
        // Mutex: when a custom image is set, the message field is ignored at
        // render time. Visually disable it AND show an explicit override
        // banner inside the "Custom content" group so the user can't miss it.
        if (msgInput) {
            msgInput.disabled = hasImage;
            msgInput.style.opacity = hasImage ? '0.5' : '';
        }
        var overrideBanner = document.getElementById('screenDeterrentOverrideBanner');
        if (overrideBanner) {
            overrideBanner.style.display = hasImage ? '' : 'none';
        }

        var badge = document.getElementById('screenDeterrentBadge');
        if (badge) {
            badge.textContent = enabled
                ? BYD.i18n.t('surveillance.screen_deterrent_on_badge')
                : BYD.i18n.t('surveillance.screen_deterrent_off_badge');
            badge.className = 'status-badge ' + (enabled ? 'active' : 'inactive');
        }

        var clearBtn = document.getElementById('screenDeterrentClearBtn');
        if (clearBtn) clearBtn.style.display = hasImage ? '' : 'none';

        // When an asset is already uploaded, the Upload button becomes
        // "Replace image" so the user understands picking a new file
        // overwrites the current asset (the latest upload is the only one
        // we keep — server cleans up siblings on every upload).
        var uploadLabel = document.getElementById('screenDeterrentUploadLabel');
        if (uploadLabel && BYD.i18n && BYD.i18n.t) {
            uploadLabel.textContent = hasImage
                ? BYD.i18n.t('surveillance.screen_deterrent_replace')
                : BYD.i18n.t('surveillance.screen_deterrent_upload');
        }

        var previewLabel = document.getElementById('screenDeterrentPreviewLabel');
        if (previewLabel && BYD.i18n && BYD.i18n.t) {
            previewLabel.textContent = isVideo
                ? BYD.i18n.t('surveillance.screen_deterrent_preview_label_video')
                : BYD.i18n.t('surveillance.screen_deterrent_preview_label');
        }

        var preview = document.getElementById('screenDeterrentPreview');
        var previewImg = document.getElementById('screenDeterrentPreviewImg');
        var previewVideo = document.getElementById('screenDeterrentPreviewVideo');
        var previewRequestId = (this._deterrentPreviewRequestId || 0) + 1;
        this._deterrentPreviewRequestId = previewRequestId;
        if (preview && previewImg) {
            previewImg.onload = null;
            previewImg.onerror = null;
            if (hasImage && imagePath) {
                // Load preview via fetch → Blob → URL.createObjectURL.
                //
                // Why not <img src="/api/...">: the BYD head-unit WebView
                // (Chrome 58) silently fails to render an <img> whose URL
                // routes through shouldInterceptRequest with a streamed
                // binary response — same firmware quirk that breaks
                // autoplay video without a Range hop.
                //
                // Why not XHR + arraybuffer + base64 data URL: btoa on a
                // 200KB+ string from a String.fromCharCode loop is O(n²)
                // and the resulting data: URL crosses Chrome 58's
                // attribute-length budget in some builds, leaving <img>
                // with a "broken image" glyph.
                //
                // fetch().then(res => res.blob()) → createObjectURL is the
                // pattern events.js uses for recording thumbnails on the
                // same WebView and is known good. revoke the previous URL
                // before assigning a new one to avoid leaking blob handles
                // across reloads.
                var self = this;
                previewImg.removeAttribute('src');
                previewImg.style.display = 'none';
                if (previewVideo) {
                    try { previewVideo.pause(); } catch (_) {}
                    previewVideo.onloadedmetadata = null;
                    previewVideo.onerror = null;
                    previewVideo.onvolumechange = null;
                    previewVideo.removeAttribute('src');
                    try { previewVideo.load(); } catch (_) {}
                    previewVideo.style.display = 'none';
                }
                if (this._lastDeterrentBlobUrl) {
                    try { URL.revokeObjectURL(this._lastDeterrentBlobUrl); } catch (_) {}
                    this._lastDeterrentBlobUrl = null;
                }
                fetch('/api/surveillance/screen-deterrent/image?t=' + Date.now(), {
                    cache: 'no-store',
                    credentials: 'same-origin'
                }).then(function (res) {
                    if (!res.ok) throw new Error('HTTP ' + res.status);
                    return res.blob();
                }).then(function (blob) {
                    if (!blob || blob.size === 0) throw new Error('empty blob');
                    if (previewRequestId !== self._deterrentPreviewRequestId) return;
                    var url = URL.createObjectURL(blob);
                    self._lastDeterrentBlobUrl = url;
                    if (isVideo && previewVideo) {
                        previewVideo.muted = true;
                        previewVideo.defaultMuted = true;
                        previewVideo.onvolumechange = function () {
                            if (!previewVideo.muted) previewVideo.muted = true;
                        };
                        previewVideo.style.display = '';
                        previewVideo.onloadedmetadata = function () {
                            if (previewRequestId !== self._deterrentPreviewRequestId) return;
                            preview.style.display = '';
                            var play = previewVideo.play();
                            if (play && play.catch) play.catch(function () {});
                        };
                        previewVideo.onerror = function () {
                            if (previewRequestId !== self._deterrentPreviewRequestId) return;
                            console.warn('[deterrent] preview <video> failed to decode blob');
                            preview.style.display = 'none';
                        };
                        previewVideo.src = url;
                        previewVideo.load();
                        return;
                    }
                    previewImg.style.display = '';
                    previewImg.onload = function () {
                        if (previewRequestId !== self._deterrentPreviewRequestId) return;
                        preview.style.display = '';
                    };
                    previewImg.onerror = function () {
                        if (previewRequestId !== self._deterrentPreviewRequestId) return;
                        console.warn('[deterrent] preview <img> failed to decode blob');
                        preview.style.display = 'none';
                    };
                    previewImg.src = url;
                }).catch(function (err) {
                    if (previewRequestId !== self._deterrentPreviewRequestId) return;
                    console.warn('[deterrent] preview load failed:', err && err.message);
                    preview.style.display = 'none';
                });
            } else {
                if (this._lastDeterrentBlobUrl) {
                    try { URL.revokeObjectURL(this._lastDeterrentBlobUrl); } catch (_) {}
                    this._lastDeterrentBlobUrl = null;
                }
                preview.style.display = 'none';
                previewImg.removeAttribute('src');
                previewImg.style.display = '';
                if (previewVideo) {
                    try { previewVideo.pause(); } catch (_) {}
                    previewVideo.onloadedmetadata = null;
                    previewVideo.onerror = null;
                    previewVideo.onvolumechange = null;
                    previewVideo.removeAttribute('src');
                    try { previewVideo.load(); } catch (_) {}
                    previewVideo.style.display = 'none';
                }
            }
        }
    },

    downloadAndSetTheme: function(url, filename, btn) {
        var origText = btn.innerHTML;
        btn.disabled = true;
        btn.textContent = this._survT('surveillance.downloading', 'Downloading...');

        var self = this;
        fetch(url)
            .then(function(res) {
                if (!res.ok) throw new Error('HTTP ' + res.status);
                return res.blob();
            })
            .then(function(blob) {
                var file = new File([blob], filename, { type: blob.type || 'image/gif' });
                self.uploadScreenDeterrentImage(file);
                btn.textContent = self._survT('surveillance.applied', 'Applied!');
                setTimeout(function() {
                    btn.innerHTML = origText;
                    btn.disabled = false;
                }, 2000);
            })
            .catch(function(err) {
                console.error('[deterrent] theme download failed:', err);
                btn.textContent = self._survT('surveillance.failed', 'Failed');
                setTimeout(function() {
                    btn.innerHTML = origText;
                    btn.disabled = false;
                }, 2000);
                if (BYD.utils && BYD.utils.toast) {
                    var localized = BYD.i18n && BYD.i18n.t
                        ? BYD.i18n.t('surveillance.theme_download_failed') : null;
                    BYD.utils.toast(localized || 'Failed to download theme', 'error');
                }
            });
    },

    testScreenDeterrent: function() {
        fetch('/api/surveillance/screen-deterrent/test', { method: 'POST' })
            .then(function(res) {
                if (!res.ok) throw new Error('HTTP ' + res.status);
                return res.json();
            })
            .then(function(data) {
                if (!BYD.utils || !BYD.utils.toast) return;
                if (data && data.success) {
                    var ok = BYD.i18n && BYD.i18n.t
                        ? BYD.i18n.t('surveillance.deterrent_test_ok') : null;
                    BYD.utils.toast(ok || 'Deterrent triggered', 'success');
                } else {
                    var fail = BYD.i18n && BYD.i18n.t
                        ? BYD.i18n.t('surveillance.deterrent_test_failed') : null;
                    BYD.utils.toast(
                        (data && data.error) || fail || 'Failed to trigger deterrent', 'error');
                }
            })
            .catch(function(err) {
                console.error('[deterrent] test failed:', err);
                if (BYD.utils && BYD.utils.toast) {
                    var fail = BYD.i18n && BYD.i18n.t
                        ? BYD.i18n.t('surveillance.deterrent_test_failed') : null;
                    BYD.utils.toast(fail || 'Failed to trigger deterrent', 'error');
                }
            });
    },

    // ==================== Geocoding (Place Tagging) ====================
    //
    // Surveillance side of the per-flow geocoding split. Toggles the
    // "surveillance" sub-section only — dashcam tagging lives on
    // recording.html. Custom Nominatim URL is shared between both pages
    // (advanced sub-section); whichever page writes last wins.

    async loadGeocoding() {
        if (this._geocodingWritesPending > 0) return false;
        const writeVersion = this._geocodingWriteVersion;
        try {
            const resp = await fetch('/api/settings/geocoding');
            const data = await resp.json();
            if (!data.success
                    || this._geocodingWritesPending > 0
                    || writeVersion !== this._geocodingWriteVersion) return false;
            const surCfg = data.surveillance || {};
            const advCfg = data.advanced || {};
            const swEnabled = document.getElementById('survGeocodingEnabled');
            const swOnline = document.getElementById('survGeocodingOnline');
            const inputUrl = document.getElementById('survGeocodingCustomUrl');
            if (swEnabled) swEnabled.checked = !!surCfg.enabled;
            if (swOnline) {
                swOnline.checked = !!surCfg.allowOnline;
                swOnline.disabled = !surCfg.enabled;
            }
            if (inputUrl) {
                inputUrl.value = advCfg.customNominatimBase || '';
                inputUrl.disabled = !surCfg.enabled;
            }
            this._geocodingState = data;
            this.reportCustomized();
            return true;
        } catch (e) {
            console.warn('Failed to load surveillance geocoding state:', e);
            return false;
        }
    },

    async _postGeocoding(delta) {
        this._geocodingWriteVersion++;
        this._geocodingWritesPending++;
        try {
            const result = await this._postJson('/api/settings/geocoding', delta);
            // The reply echoes the whole saved geocoding state.
            if (result) {
                this._geocodingState = result;
                this.reportCustomized();
            }
            return result;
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

    _setGeocodingBusy(busy) {
        const enabled = document.getElementById('survGeocodingEnabled');
        const online = document.getElementById('survGeocodingOnline');
        const input = document.getElementById('survGeocodingCustomUrl');
        if (enabled) enabled.disabled = busy;
        const featureEnabled = !!(enabled && enabled.checked);
        if (online) online.disabled = busy || !featureEnabled;
        if (input) input.disabled = busy || !featureEnabled;
    },

    async toggleGeocodingEnabled() {
        const sw = document.getElementById('survGeocodingEnabled');
        if (!sw || !this._hydrated || sw.disabled) return;
        const enabled = sw.checked;
        this._setGeocodingBusy(true);
        try {
            const result = await this._postGeocoding({ surveillance: { enabled } });
            if (result) {
                const sur = result.surveillance || {};
                sw.checked = !!sur.enabled;
                if (BYD.utils && BYD.utils.toast) {
                    const key = sur.enabled
                        ? 'surveillance.geocoding_enabled_toast'
                        : 'surveillance.geocoding_disabled_toast';
                    BYD.utils.toast(BYD.i18n.t(key), 'success');
                }
            } else {
                sw.checked = !enabled;
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(BYD.i18n.t('surveillance.geocoding_update_failed'), 'error');
                }
            }
        } finally {
            this._setGeocodingBusy(false);
        }
    },

    async toggleGeocodingOnline() {
        const sw = document.getElementById('survGeocodingOnline');
        if (!sw || !this._hydrated || sw.disabled) return;
        const allowOnline = sw.checked;
        this._setGeocodingBusy(true);
        try {
            const result = await this._postGeocoding({ surveillance: { allowOnline } });
            if (result && result.surveillance) {
                sw.checked = !!result.surveillance.allowOnline;
            } else {
                sw.checked = !allowOnline;
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(BYD.i18n.t('surveillance.geocoding_update_failed'), 'error');
                }
            }
        } finally {
            this._setGeocodingBusy(false);
        }
    },

    async saveGeocodingCustomUrl() {
        const input = document.getElementById('survGeocodingCustomUrl');
        if (!input || !this._hydrated || input.disabled) return;
        const url = (input.value || '').trim();
        this._setGeocodingBusy(true);
        try {
            const result = await this._postGeocoding({
                advanced: { customNominatimBase: url }
            });
            if (result && result.advanced) {
                input.value = result.advanced.customNominatimBase || '';
            } else {
                await this._reloadGeocodingWhenIdle();
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(BYD.i18n.t('surveillance.geocoding_update_failed'), 'error');
                }
            }
        } finally {
            this._setGeocodingBusy(false);
        }
    },

    // ==================== OEM Dashcam tab ====================
    //
    // Surveillance.html has a dedicated "OEM Dashcam" tab with the
    // surveillanceMode picker (Off | Continuous | Smart), status badge,
    // and native DVR control. The burn-in telemetry toggle lives only
    // on recording.html (it stamps speed/GPS/timestamp into dvr_*.mp4
    // for active dashcam recording, not parked surveillance clips).
    // Both pages use the same i18n keys under "oem_dashcam.*" — the
    // only difference is which mode field is written (recordingMode
    // vs surveillanceMode) and which one drives Apply on each page.

    async loadOemDashcam() {
        // Token-based dedup — see recording.js mirror.
        const myToken = (this._oemLoadToken || 0) + 1;
        this._oemLoadToken = myToken;
        const cardForBusy = document.getElementById('oemDashcamMainCard');
        const selectorForBusy = cardForBusy ? cardForBusy.querySelector('.mode-selector') : null;
        if (selectorForBusy) {
            selectorForBusy.setAttribute('aria-busy', 'true');
            selectorForBusy.setAttribute('data-hydrating', 'true');
        }
        // Track id-unset early-return so the finally doesn't clobber
        // the badge's hidden state — see recording.js mirror.
        let runIsIdUnset = false;
        try {
            const qres = await fetch('/api/settings/quality');
            const qdata = await qres.json();
            if (this._oemLoadToken !== myToken) return;   // superseded
            const oem = qdata && qdata.oemDashcam;
            const card = document.getElementById('oemDashcamMainCard');
            if (!card) return;
            const idUnset = !oem
                || typeof oem.oemDashcamCameraId !== 'number'
                || oem.oemDashcamCameraId < 0;
            // Cached on `this` so the parallel _renderOemNativeDvrCard()
            // race-in (loadOemNativeDvr's fetch resolves AFTER this run
            // hides the card) and the loadOemDashcam catch path can
            // both observe the latest id-unset state.
            this._oemIdUnset = idUnset;
            const idUnsetRow = document.getElementById('oemDashcamIdUnsetRow');
            if (idUnsetRow) idUnsetRow.style.display = idUnset ? '' : 'none';
            const modeRow = document.getElementById('oemSurvModeRow');
            const modeSelector = card.querySelector('.mode-selector');
            const statusRow = document.getElementById('oemPipelineStatusRow');
            [modeRow, modeSelector, statusRow].forEach(el => {
                if (el) el.style.display = idUnset ? 'none' : '';
            });
            // Hide the native DVR card when there's no OEM id configured
            // (disable-factory-DVR is meaningless without an OEM pipeline
            // to take over).
            const oemNativeDvrCard = document.getElementById('oemNativeDvrCard');
            if (oemNativeDvrCard && idUnset) oemNativeDvrCard.style.display = 'none';
            const idUnsetBadge = document.getElementById('oemPipelineBadge');
            if (idUnsetBadge) idUnsetBadge.style.display = idUnset ? 'none' : '';
            if (idUnset) { runIsIdUnset = true; return; }

            // Telemetry burn-in lives only on recording.html now, so we
            // pull just the OEM config here. Single fetch keeps first-paint
            // latency lower than the prior parallel pair.
            let sdata = {};
            try {
                const r = await fetch('/api/oem-dashcam/config');
                sdata = await r.json();
            } catch (_) {}
            if (this._oemLoadToken !== myToken) return;   // superseded
            let mode = (sdata && sdata.surveillanceMode) ? String(sdata.surveillanceMode).toLowerCase() : 'off';
            if (mode !== 'off' && mode !== 'continuous' && mode !== 'smart') mode = 'off';
            // Mirror onto this.config so the dirty diff has a stable key
            // to compare against. The savedConfig snapshot is updated too
            // so a fresh load doesn't immediately mark the OEM tab dirty.
            this.config.oemSurveillanceMode = mode;
            if (this.savedConfig) this.savedConfig.oemSurveillanceMode = mode;
            document.querySelectorAll('input[name="oemSurveillanceMode"]').forEach(function (r) {
                r.checked = (r.value === mode);
                const c = r.closest('.mode-option').querySelector('.mode-card');
                if (c) c.classList.toggle('mode-card-active', r.checked);
            });
            // Hydrated — drop the dim/busy state.
            const selector = card.querySelector('.mode-selector');
            if (selector) {
                selector.removeAttribute('aria-busy');
                selector.removeAttribute('data-hydrating');
            }

            BYD.oemDashcamSettings.renderStatus(this, mode, sdata,
                'oem_dashcam.status_hint_continuous_surveillance',
                'oem_dashcam.status_hint_smart_surveillance');
        } catch (e) {
            console.warn('Failed to load OEM surveillance mode:', e);
            BYD.oemDashcamSettings.loadFailed(this, myToken);
        } finally {
            BYD.oemDashcamSettings.finishLoad(this, myToken, selectorForBusy, runIsIdUnset);
            // The OEM mode and the native DVR card's visibility come from this load.
            this.reportCustomized();
        }
    },

    _pollOemDashcamUntilSettled() {
        BYD.oemDashcamSettings.poll(this);
    },

    setOemSurveillanceMode(mode) {
        if (mode !== 'off' && mode !== 'continuous' && mode !== 'smart') return;
        // Repaint highlights immediately so the click feels instant; the
        // actual /api/oem-dashcam/config POST waits for Apply.
        this.config.oemSurveillanceMode = mode;
        document.querySelectorAll('input[name="oemSurveillanceMode"]').forEach(function (r) {
            r.checked = (r.value === mode);
            const c = r.closest('.mode-option').querySelector('.mode-card');
            if (c) c.classList.toggle('mode-card-active', r.value === mode);
        });
        this.markChanged();
    },

    // ==================== Native DVR (com.byd.cdr) ====================

    _renderOemNativeDvrCard(state) {
        this._oemNativeDvrState = state;
        const card = document.getElementById('oemNativeDvrCard');
        const label = document.getElementById('oemNativeDvrStatusLabel');
        const btn = document.getElementById('oemNativeDvrToggleBtn');
        if (!card || !label || !btn) return;
        if (state === 'not_installed') {
            card.style.display = 'none';
            return;
        }
        // If the OEM run has already hidden the card because the camera
        // id isn't configured, don't resurrect it from a parallel
        // /api/oem-dashcam/native-dvr/status load that came back later.
        if (this._oemIdUnset !== true) {
            card.style.display = '';
        }
        if (state === 'disabled') {
            label.setAttribute('data-i18n', 'oem_dashcam.native_dvr_status_disabled');
            label.textContent = BYD.i18n.t('oem_dashcam.native_dvr_status_disabled');
            btn.setAttribute('data-i18n', 'oem_dashcam.native_dvr_enable');
            btn.textContent = BYD.i18n.t('oem_dashcam.native_dvr_enable');
            btn.classList.remove('btn-danger');
            btn.classList.add('btn-primary');
            btn.dataset.action = 'enable';
        } else {
            label.setAttribute('data-i18n', 'oem_dashcam.native_dvr_status_enabled');
            label.textContent = BYD.i18n.t('oem_dashcam.native_dvr_status_enabled');
            btn.setAttribute('data-i18n', 'oem_dashcam.native_dvr_disable');
            btn.textContent = BYD.i18n.t('oem_dashcam.native_dvr_disable');
            btn.classList.remove('btn-primary');
            btn.classList.add('btn-danger');
            btn.dataset.action = 'disable';
        }
    },

    async loadOemNativeDvr() {
        try {
            const resp = await fetch('/api/oem-dashcam/native-dvr/status');
            const data = await resp.json();
            if (data && data.success) {
                this._renderOemNativeDvrCard(data.state || 'enabled');
                this.reportCustomized();
            }
        } catch (e) {
            console.warn('Failed to load native DVR state:', e);
        }
    },

    async toggleOemNativeDvr() {
        const btn = document.getElementById('oemNativeDvrToggleBtn');
        if (!btn) return;
        const action = btn.dataset.action === 'enable' ? 'enable' : 'disable';
        const url = '/api/oem-dashcam/native-dvr/' + action;
        btn.disabled = true;
        try {
            const resp = await fetch(url, { method: 'POST' });
            const data = await resp.json();
            const newState = (data && data.state) || 'enabled';
            this._renderOemNativeDvrCard(newState);
            this.reportCustomized();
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

    // ==================== Sentry Recording Layout ====================
    //
    // Sentry's OWN composition layout, independent of the dashcam recording
    // layout on the recording page. Standard = 2x2 360 mosaic (default).
    // Dashcam = forward road view on top with the 360 left/rear/right cameras
    // along the bottom. Saves immediately (not via the Apply button), mirroring
    // the dashcam layout card in recording.js. Hits
    // /api/settings/surveillance-layout and reuses the recording.layout_* i18n
    // strings (already translated in every language).

    async loadSurveillanceLayout() {
        if (this._layoutWritePending) return false;
        const writeVersion = this._layoutWriteVersion;
        try {
            const resp = await fetch('/api/settings/surveillance-layout');
            const data = await resp.json();
            if (data.success
                    && !this._layoutWritePending
                    && writeVersion === this._layoutWriteVersion) {
                this._layoutLoaded = true;
                this._applySurveillanceLayoutState(data);
                return true;
            }
        } catch (e) {
            console.warn('Failed to load surveillance layout:', e);
        }
        return false;
    },

    _updateSurveillanceWindshieldVisibility(layout) {
        const subSetting = document.getElementById('survWindshieldRow');
        if (subSetting) {
            subSetting.style.display = layout === 'dashcam' ? 'flex' : 'none';
        }
    },

    _applySurveillanceLayoutButtons(layout) {
        const group = document.getElementById('survLayoutBtns');
        if (!group) return;
        group.querySelectorAll('.btn-toggle').forEach(btn =>
            btn.classList.toggle('active', btn.dataset.value === layout));
    },

    _applySurveillanceLayoutState(data) {
        this._surveillanceLayout = data.layout || 'standard';
        this._surveillanceUseWindshield = !!data.dashcamUseWindshield;
        this._surveillanceWindshieldAvailable = !!data.windshieldAvailable;
        this._applySurveillanceLayoutButtons(this._surveillanceLayout);
        this._updateSurveillanceWindshieldVisibility(this._surveillanceLayout);

        const wsToggle = document.getElementById('survUseWindshield');
        if (wsToggle) {
            wsToggle.checked = this._surveillanceUseWindshield;
            wsToggle.disabled = this._layoutWritePending
                || !this._surveillanceWindshieldAvailable;
        }

        const infoLine = document.getElementById('survWindshieldCameraInfo');
        if (infoLine) {
            if (!this._surveillanceWindshieldAvailable) {
                infoLine.textContent = BYD.i18n.t('recording.layout_windshield_unavailable');
                infoLine.style.display = 'block';
            } else {
                infoLine.style.display = 'none';
            }
        }
        this.reportCustomized();
    },

    async setSurveillanceLayout(layout) {
        if (!this._hydrated || this._layoutWritePending
                || (layout !== 'standard' && layout !== 'dashcam')) return;
        this._applySurveillanceLayoutButtons(layout);
        this._updateSurveillanceWindshieldVisibility(layout);
        await this._saveSurveillanceLayout();
    },

    async toggleSurveillanceWindshield() {
        if (!this._hydrated || this._layoutWritePending) return;
        await this._saveSurveillanceLayout();
    },

    async _saveSurveillanceLayout() {
        const group = document.getElementById('survLayoutBtns');
        const active = group ? group.querySelector('.btn-toggle.active') : null;
        const layout = active ? active.dataset.value : 'standard';

        const wsToggle = document.getElementById('survUseWindshield');
        const dashcamUseWindshield = wsToggle ? wsToggle.checked : false;

        this._layoutWriteVersion++;
        this._layoutWritePending = true;
        if (group) {
            group.querySelectorAll('.btn-toggle').forEach(btn => { btn.disabled = true; });
        }
        if (wsToggle) wsToggle.disabled = true;
        try {
            const data = await this._postJson('/api/settings/surveillance-layout', {
                layout,
                dashcamUseWindshield
            });
            if (data) {
                this._layoutLoaded = true;
                this._applySurveillanceLayoutState(data);

                if (BYD.utils && BYD.utils.toast) {
                    const key = data.layout === 'dashcam' ? 'recording.layout_dashcam_toast' : 'recording.layout_standard_toast';
                    BYD.utils.toast(BYD.i18n.t(key), 'success');
                }
            } else {
                this._applySurveillanceLayoutState({
                    layout: this._surveillanceLayout,
                    dashcamUseWindshield: this._surveillanceUseWindshield,
                    windshieldAvailable: this._surveillanceWindshieldAvailable
                });
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(BYD.i18n.t('recording.layout_update_failed'), 'error');
                }
            }
        } finally {
            this._layoutWritePending = false;
            if (group) {
                group.querySelectorAll('.btn-toggle').forEach(btn => { btn.disabled = false; });
            }
            if (wsToggle) {
                wsToggle.disabled = !this._surveillanceWindshieldAvailable;
            }
        }
    },

    // ==================== Floating Status Overlay ====================
    // Same persisted statusOverlay section used by Android Settings → Overlay.

    _statusOverlaySettings: null,
    _statusOverlayWritePending: false,
    _statusOverlayReadGeneration: 0,

    async loadStatusOverlaySettings() {
        if (this._statusOverlayWritePending) return false;
        const readGeneration = ++this._statusOverlayReadGeneration;
        try {
            const resp = await fetch('/api/settings/status-overlay', { cache: 'no-store' });
            const data = await resp.json();
            if (!data || data.success !== true || this._statusOverlayWritePending ||
                    readGeneration !== this._statusOverlayReadGeneration) return false;
            this._statusOverlaySettings = {
                cameraVisible: !!data.cameraVisible,
                replayVisible: !!data.replayVisible,
                tripVisible: !!data.tripVisible,
                chipOpacity: data.chipOpacity,
                iconOpacity: data.iconOpacity,
                iconSizeDp: data.iconSizeDp
            };
            document.getElementById('statusOverlayCamera').checked = this._statusOverlaySettings.cameraVisible;
            document.getElementById('statusOverlayReplay').checked = this._statusOverlaySettings.replayVisible;
            document.getElementById('statusOverlayTrip').checked = this._statusOverlaySettings.tripVisible;
            document.getElementById('statusOverlayChipOpacity').value =
                Math.floor((100 - this._statusOverlaySettings.chipOpacity) / 5) * 5;
            document.getElementById('statusOverlayIconOpacity').value =
                Math.floor((100 - this._statusOverlaySettings.iconOpacity) / 5) * 5;
            document.getElementById('statusOverlayIconSize').value =
                12 + Math.floor((this._statusOverlaySettings.iconSizeDp - 12) / 2) * 2;
            this.previewStatusOverlaySlider('chipOpacity');
            this.previewStatusOverlaySlider('iconOpacity');
            this.previewStatusOverlaySlider('iconSizeDp');
            this.setStatusOverlayBusy(false);
            this.reportCustomized();
            return true;
        } catch (e) {
            console.warn('Failed to load floating status overlay settings:', e);
            return false;
        }
    },

    setStatusOverlayBusy(busy) {
        if (busy) this._statusOverlayReadGeneration++;
        document.querySelectorAll('#statusOverlaySettings .status-overlay-control').forEach(control => {
            control.disabled = busy || !this._hydrated || !this._statusOverlaySettings;
        });
        this._statusOverlayWritePending = busy;
    },

    previewStatusOverlaySlider(key) {
        const ids = { chipOpacity: 'statusOverlayChipOpacity', iconOpacity: 'statusOverlayIconOpacity', iconSizeDp: 'statusOverlayIconSize' };
        const labels = { chipOpacity: 'statusOverlayChipOpacityValue', iconOpacity: 'statusOverlayIconOpacityValue', iconSizeDp: 'statusOverlayIconSizeValue' };
        const input = document.getElementById(ids[key]);
        const label = document.getElementById(labels[key]);
        if (!input || !label) return;
        label.textContent = key === 'iconSizeDp' ? input.value : (input.value + '%');
    },

    async toggleStatusOverlay(key) {
        if (!this._hydrated || this._statusOverlayWritePending ||
                !['cameraVisible', 'replayVisible', 'tripVisible'].includes(key)) return;
        const ids = { cameraVisible: 'statusOverlayCamera', replayVisible: 'statusOverlayReplay', tripVisible: 'statusOverlayTrip' };
        const control = document.getElementById(ids[key]);
        const desired = control.checked;
        this.setStatusOverlayBusy(true);
        const data = await this._postJson('/api/settings/status-overlay', { [key]: desired });
        if (data && data.success) {
            this._statusOverlaySettings[key] = !!data[key];
            control.checked = this._statusOverlaySettings[key];
            if (BYD.utils && BYD.utils.toast) BYD.utils.toast(this._survT('surveillance.status_overlay_saved', 'Status indicator settings saved'), 'success');
            this.setStatusOverlayBusy(false);
            this.reportCustomized();
        } else {
            this._statusOverlayWritePending = false;
            await this.loadStatusOverlaySettings();
            if (BYD.utils && BYD.utils.toast) BYD.utils.toast(this._survT('surveillance.status_overlay_save_failed', 'Could not save status indicator settings'), 'error');
        }
    },

    async saveStatusOverlaySlider(key) {
        if (!this._hydrated || this._statusOverlayWritePending ||
                !['chipOpacity', 'iconOpacity', 'iconSizeDp'].includes(key)) return;
        const ids = { chipOpacity: 'statusOverlayChipOpacity', iconOpacity: 'statusOverlayIconOpacity', iconSizeDp: 'statusOverlayIconSize' };
        const input = document.getElementById(ids[key]);
        const desired = key === 'iconSizeDp' ? Number(input.value) : 100 - Number(input.value);
        const previous = this._statusOverlaySettings[key];
        this.setStatusOverlayBusy(true);
        const data = await this._postJson('/api/settings/status-overlay', { [key]: desired });
        if (data && data.success) {
            this._statusOverlaySettings[key] = data[key];
            this.previewStatusOverlaySlider(key);
            if (BYD.utils && BYD.utils.toast) BYD.utils.toast(this._survT('surveillance.status_overlay_saved', 'Status indicator settings saved'), 'success');
            this.setStatusOverlayBusy(false);
            this.reportCustomized();
        } else {
            this._statusOverlaySettings[key] = previous;
            this._statusOverlayWritePending = false;
            await this.loadStatusOverlaySettings();
            if (BYD.utils && BYD.utils.toast) BYD.utils.toast(this._survT('surveillance.status_overlay_save_failed', 'Could not save status indicator settings'), 'error');
        }
    },

    // ==================== Surveillance Telemetry Overlay ====================
    // ACC-off flow. Own master toggle + field selection, never shared with the
    // ACC-on recording overlay. Self-contained here because recording.js isn't
    // loaded on this page.

    _telemetryCatalog: null,
    _telemetryFields: { accOn: [], surveillance: [], oemDashcam: [] },

    async loadSurvTelemetryOverlay() {
        if (this._telemetryWritesPending > 0) return false;
        const writeVersion = this._telemetryWriteVersion;
        try {
            const resp = await fetch('/api/settings/telemetry-overlay');
            const data = await resp.json();
            if (!data.success
                    || this._telemetryWritesPending > 0
                    || writeVersion !== this._telemetryWriteVersion) return false;
            const toggle = document.getElementById('survTelemetryOverlayEnabled');
            if (toggle) toggle.checked = !!data.surveillanceEnabled;
            this._telemetryCatalog = data.fieldCatalog || null;
            if (data.fields) this._telemetryFields = data.fields;
            this.renderSurvTelemetryFields();
            this.updateSurvTelemetryFieldsVisibility(!!(toggle && toggle.checked));
            this.reportCustomized();
            return true;
        } catch (e) {
            console.warn('Failed to load surveillance telemetry overlay:', e);
            return false;
        }
    },

    async _postSurvTelemetry(body) {
        this._telemetryWriteVersion++;
        this._telemetryWritesPending++;
        try {
            return await this._postJson('/api/settings/telemetry-overlay', body);
        } finally {
            this._telemetryWritesPending--;
        }
    },

    _setSurvTelemetryBusy(busy) {
        const toggle = document.getElementById('survTelemetryOverlayEnabled');
        if (toggle) toggle.disabled = busy;
        const grid = document.getElementById('telemetryFieldsSurveillanceGrid');
        if (grid) {
            grid.querySelectorAll('input[type=checkbox]').forEach(cb => {
                cb.disabled = busy;
            });
        }
    },

    survTelemetryFieldLabel(key) {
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

    renderSurvTelemetryFields() {
        const grid = document.getElementById('telemetryFieldsSurveillanceGrid');
        if (!grid || !this._telemetryCatalog) return;
        if (this._telemetryFieldPostInFlight > 0) return;
        const selected = new Set(this._telemetryFields.surveillance || []);
        grid.innerHTML = '';
        this._telemetryCatalog.forEach(f => {
            const label = document.createElement('label');
            label.className = 'checkbox-item' + (selected.has(f.key) ? ' active' : '');
            const cb = document.createElement('input');
            cb.type = 'checkbox';
            cb.id = 'telField_surveillance_' + f.key;
            cb.checked = selected.has(f.key);
            cb.addEventListener('change', () => {
                label.classList.toggle('active', cb.checked);
                this.toggleSurvTelemetryField();
            });
            const span = document.createElement('span');
            span.textContent = this.survTelemetryFieldLabel(f.key);
            label.appendChild(cb);
            label.appendChild(span);
            grid.appendChild(label);
        });
    },

    updateSurvTelemetryFieldsVisibility(visible) {
        const wrap = document.getElementById('telemetryFieldsSurveillance');
        if (wrap) wrap.style.display = visible ? '' : 'none';
    },

    async toggleSurvTelemetryField() {
        if (!this._hydrated || this._telemetryFieldPostInFlight > 0) return;
        const grid = document.getElementById('telemetryFieldsSurveillanceGrid');
        const keys = [];
        if (grid) grid.querySelectorAll('input[type=checkbox]').forEach(cb => {
            if (cb.checked) keys.push(cb.id.replace('telField_surveillance_', ''));
        });
        this._telemetryFields.surveillance = keys;
        this._telemetryFieldPostInFlight++;
        this._setSurvTelemetryBusy(true);
        let failed = false;
        try {
            const data = await this._postSurvTelemetry({
                fields: { surveillance: keys }
            });
            failed = !data;
            if (data && data.fields) this._telemetryFields = data.fields;
        } finally {
            this._telemetryFieldPostInFlight--;
            if (this._telemetryFieldPostInFlight === 0) {
                if (failed) await this.loadSurvTelemetryOverlay();
                else this.renderSurvTelemetryFields();
                this._setSurvTelemetryBusy(false);
                this.reportCustomized();
            }
        }
    },

    async toggleSurvTelemetryOverlay() {
        const toggle = document.getElementById('survTelemetryOverlayEnabled');
        if (!toggle || !this._hydrated || toggle.disabled) return;
        const enabled = toggle.checked;
        this._setSurvTelemetryBusy(true);
        try {
            const data = await this._postSurvTelemetry({
                surveillanceEnabled: enabled
            });
            if (data) {
                toggle.checked = !!data.surveillanceEnabled;
                this.updateSurvTelemetryFieldsVisibility(!!data.surveillanceEnabled);
                if (BYD.utils && BYD.utils.toast) {
                    BYD.utils.toast(data.surveillanceEnabled
                        ? BYD.i18n.t('recording.telemetry_overlay_enabled')
                        : BYD.i18n.t('recording.telemetry_overlay_disabled'), 'success');
                }
            } else {
                toggle.checked = !enabled;
                if (BYD.utils && BYD.utils.toast) BYD.utils.toast(BYD.i18n.t('recording.overlay_update_failed'), 'error');
            }
        } finally {
            this._setSurvTelemetryBusy(false);
            this.reportCustomized();
        }
    }
};

// Alias for backward compatibility
window.SurvSettings = BYD.surveillance;

// ── BYD Cloud Account Setup ─────────────────────────────────────────────

window.BydCloud = {
    /** Catalog lookup with an English fallback for when the catalog is not loaded. */
    _bydT(key, fallback, vars) {
        const v = BYD && BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key, vars) : null;
        return (v && v !== key) ? v : fallback;
    },
    isConfigured: false,
    _mergeReady: false,
    _mergeWriteQueue: Promise.resolve(),
    _mergeWritesPending: 0,
    _mergeWriteVersion: 0,
    _cloudDataMerge: false,
    // Region key → existing surveillance.byd_region_* i18n key. The "no" entry
    // is BYD's own region key for Middle East / Africa (legacy from when the
    // region first launched on the -no.byd.auto host); it is NOT Norway, which
    // maps to the "eu" node. The english fallback labels here are only used
    // before the i18n catalog has loaded.
    regionLabels: {
        eu:   { i18n: 'surveillance.byd_region_eu',   en: 'Europe' },
        sg:   { i18n: 'surveillance.byd_region_sg',   en: 'Singapore / APAC' },
        au:   { i18n: 'surveillance.byd_region_au',   en: 'Australia' },
        br:   { i18n: 'surveillance.byd_region_br',   en: 'Brazil' },
        jp:   { i18n: 'surveillance.byd_region_jp',   en: 'Japan' },
        uz:   { i18n: 'surveillance.byd_region_uz',   en: 'Uzbekistan' },
        no:   { i18n: 'surveillance.byd_region_mena', en: 'Middle East / Africa' },
        mx:   { i18n: 'surveillance.byd_region_mx',   en: 'Mexico / Latin America' },
        id:   { i18n: 'surveillance.byd_region_id',   en: 'Indonesia' },
        tr:   { i18n: 'surveillance.byd_region_tr',   en: 'Turkey' },
        kr:   { i18n: 'surveillance.byd_region_kr',   en: 'Korea' },
        in:   { i18n: 'surveillance.byd_region_in',   en: 'India' },
        vn:   { i18n: 'surveillance.byd_region_vn',   en: 'Vietnam' },
        sa:   { i18n: 'surveillance.byd_region_sa',   en: 'Saudi Arabia' },
        om:   { i18n: 'surveillance.byd_region_om',   en: 'Oman' },
        kz:   { i18n: 'surveillance.byd_region_kz',   en: 'Kazakhstan' },
        cn:   { i18n: 'surveillance.byd_region_cn',   en: 'China (mainland)' }
    },
    defaultCountriesByRegion: {
        eu: 'GB', sg: 'SG', au: 'AU', br: 'BR', jp: 'JP', uz: 'UZ',
        no: 'AE', mx: 'MX', id: 'ID', tr: 'TR', kr: 'KR', in: 'IN',
        vn: 'VN', sa: 'SA', om: 'OM', kz: 'KZ', cn: 'CN'
    },
    countries: [
        { name: 'Albania', code: 'AL', language: 'en', region: 'eu' },
        { name: 'Argentina', code: 'AR', language: 'es', region: 'mx' },
        { name: 'Australia', code: 'AU', language: 'en', region: 'au' },
        { name: 'Austria', code: 'AT', language: 'de', region: 'eu' },
        { name: 'Bahrain', code: 'BH', language: 'ar', region: 'no' },
        { name: 'Bangladesh', code: 'BD', language: 'en', region: 'sg' },
        { name: 'Belgium', code: 'BE', language: 'en', region: 'eu' },
        { name: 'Bhutan', code: 'BT', language: 'en', region: 'sg' },
        { name: 'Bolivia', code: 'BO', language: 'es', region: 'mx' },
        { name: 'Bosnia and Herzegovina', code: 'BA', language: 'en', region: 'eu' },
        { name: 'Brazil', code: 'BR', language: 'pt', region: 'br' },
        { name: 'Brunei', code: 'BN', language: 'en', region: 'sg' },
        { name: 'Bulgaria', code: 'BG', language: 'en', region: 'eu' },
        { name: 'Cambodia', code: 'KH', language: 'en', region: 'sg' },
        { name: 'Chile', code: 'CL', language: 'es', region: 'mx' },
        { name: 'China', code: 'CN', language: 'zh', region: 'cn' },
        { name: 'Colombia', code: 'CO', language: 'es', region: 'mx' },
        { name: 'Costa Rica', code: 'CR', language: 'es', region: 'mx' },
        { name: 'Croatia', code: 'HR', language: 'en', region: 'eu' },
        { name: 'Cyprus', code: 'CY', language: 'en', region: 'eu' },
        { name: 'Czech Republic', code: 'CZ', language: 'en', region: 'eu' },
        { name: 'Denmark', code: 'DK', language: 'en', region: 'eu' },
        { name: 'Dominican Republic', code: 'DO', language: 'es', region: 'mx' },
        { name: 'Ecuador', code: 'EC', language: 'es', region: 'mx' },
        { name: 'Egypt', code: 'EG', language: 'ar', region: 'no' },
        { name: 'El Salvador', code: 'SV', language: 'es', region: 'mx' },
        { name: 'Estonia', code: 'EE', language: 'en', region: 'eu' },
        { name: 'Finland', code: 'FI', language: 'en', region: 'eu' },
        { name: 'France', code: 'FR', language: 'fr', region: 'eu' },
        { name: 'French Polynesia', code: 'PF', language: 'fr', region: 'sg' },
        { name: 'Germany', code: 'DE', language: 'de', region: 'eu' },
        { name: 'Greece', code: 'GR', language: 'en', region: 'eu' },
        { name: 'Guatemala', code: 'GT', language: 'es', region: 'mx' },
        { name: 'Hong Kong', code: 'HK', language: 'zh_TW', region: 'sg' },
        { name: 'Honduras', code: 'HN', language: 'es', region: 'mx' },
        { name: 'Hungary', code: 'HU', language: 'en', region: 'eu' },
        { name: 'Iceland', code: 'IS', language: 'en', region: 'eu' },
        { name: 'India', code: 'IN', language: 'en', region: 'in' },
        { name: 'Indonesia', code: 'ID', language: 'id', region: 'id' },
        { name: 'Ireland', code: 'IE', language: 'en', region: 'eu' },
        { name: 'Israel', code: 'IL', language: 'he', region: 'eu' },
        { name: 'Italy', code: 'IT', language: 'it', region: 'eu' },
        { name: 'Japan', code: 'JP', language: 'ja', region: 'jp' },
        { name: 'Jordan', code: 'JO', language: 'ar', region: 'no' },
        { name: 'Kazakhstan', code: 'KZ', language: 'ru', region: 'kz' },
        { name: 'Kosovo', code: 'XK', language: 'en', region: 'eu' },
        { name: 'Kuwait', code: 'KW', language: 'ar', region: 'no' },
        { name: 'Laos', code: 'LA', language: 'en', region: 'sg' },
        { name: 'Latvia', code: 'LV', language: 'en', region: 'eu' },
        { name: 'Liechtenstein', code: 'LI', language: 'de', region: 'eu' },
        { name: 'Lithuania', code: 'LT', language: 'en', region: 'eu' },
        { name: 'Luxembourg', code: 'LU', language: 'fr', region: 'eu' },
        { name: 'Macao', code: 'MO', language: 'zh_TW', region: 'sg' },
        { name: 'Malaysia', code: 'MY', language: 'en', region: 'sg' },
        { name: 'Maldives', code: 'MV', language: 'en', region: 'sg' },
        { name: 'Malta', code: 'MT', language: 'en', region: 'eu' },
        { name: 'Mauritius', code: 'MU', language: 'en', region: 'no' },
        { name: 'Mexico', code: 'MX', language: 'es', region: 'mx' },
        { name: 'Moldova', code: 'MD', language: 'ru', region: 'eu' },
        { name: 'Monaco', code: 'MC', language: 'fr', region: 'eu' },
        { name: 'Mongolia', code: 'MN', language: 'en', region: 'sg' },
        { name: 'Montenegro', code: 'ME', language: 'en', region: 'eu' },
        { name: 'Morocco', code: 'MA', language: 'ar', region: 'no' },
        { name: 'Myanmar', code: 'MM', language: 'en', region: 'sg' },
        { name: 'Nepal', code: 'NP', language: 'en', region: 'sg' },
        { name: 'Netherlands', code: 'NL', language: 'nl', region: 'eu' },
        { name: 'New Caledonia', code: 'NC', language: 'fr', region: 'sg' },
        { name: 'New Zealand', code: 'NZ', language: 'en', region: 'au' },
        { name: 'Nicaragua', code: 'NI', language: 'es', region: 'mx' },
        { name: 'North Macedonia', code: 'MK', language: 'en', region: 'eu' },
        { name: 'Norway', code: 'NO', language: 'en', region: 'eu' },
        { name: 'Oman', code: 'OM', language: 'ar', region: 'om' },
        { name: 'Pakistan', code: 'PK', language: 'en', region: 'sg' },
        { name: 'Panama', code: 'PA', language: 'es', region: 'mx' },
        { name: 'Paraguay', code: 'PY', language: 'es', region: 'mx' },
        { name: 'Peru', code: 'PE', language: 'es', region: 'mx' },
        { name: 'Philippines', code: 'PH', language: 'en', region: 'sg' },
        { name: 'Poland', code: 'PL', language: 'en', region: 'eu' },
        { name: 'Portugal', code: 'PT', language: 'pt', region: 'eu' },
        { name: 'Qatar', code: 'QA', language: 'ar', region: 'no' },
        { name: 'Reunion Island', code: 'RE', language: 'fr', region: 'no' },
        { name: 'Romania', code: 'RO', language: 'en', region: 'eu' },
        { name: 'Saudi Arabia', code: 'SA', language: 'ar', region: 'sa' },
        { name: 'Serbia', code: 'RS', language: 'en', region: 'eu' },
        { name: 'Singapore', code: 'SG', language: 'en', region: 'sg' },
        { name: 'Slovakia', code: 'SK', language: 'en', region: 'eu' },
        { name: 'Slovenia', code: 'SI', language: 'en', region: 'eu' },
        { name: 'South Africa', code: 'ZA', language: 'en', region: 'no' },
        { name: 'South Korea', code: 'KR', language: 'ko', region: 'kr' },
        { name: 'Spain', code: 'ES', language: 'es', region: 'eu' },
        { name: 'Sri Lanka', code: 'LK', language: 'en', region: 'sg' },
        { name: 'Sweden', code: 'SE', language: 'en', region: 'eu' },
        { name: 'Switzerland', code: 'CH', language: 'de', region: 'eu' },
        { name: 'Thailand', code: 'TH', language: 'th', region: 'sg' },
        { name: 'Turkey', code: 'TR', language: 'tr', region: 'tr' },
        { name: 'Ukraine', code: 'UA', language: 'ru', region: 'eu' },
        { name: 'United Arab Emirates', code: 'AE', language: 'ar', region: 'no' },
        { name: 'United Kingdom', code: 'GB', language: 'en', region: 'eu' },
        { name: 'Uruguay', code: 'UY', language: 'es', region: 'mx' },
        { name: 'Uzbekistan', code: 'UZ', language: 'ru', region: 'uz' },
        { name: 'Vatican City', code: 'VA', language: 'it', region: 'eu' },
        { name: 'Vietnam', code: 'VN', language: 'vi', region: 'vn' }
    ],

    normalizeRegion(region) {
        if (region === 'kr-ali') return 'kr';
        return this.regionLabels[region] ? region : 'eu';
    },

    countryLabel(country) {
        var key = 'byd_cloud.countries.' + country.code;
        var localized = BYD && BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key) : null;
        return (localized && localized !== key) ? localized : country.name;
    },

    ensureCountryOptions() {
        const select = document.getElementById('bydCountryCode');
        if (!select) return;
        var lang = (BYD && BYD.i18n && BYD.i18n.getLang) ? (BYD.i18n.getLang() || '') : '';
        if (!this._countryLocaleHooked && BYD && BYD.i18n
                && typeof BYD.i18n.onChange === 'function') {
            this._countryLocaleHooked = true;
            var self = this;
            BYD.i18n.onChange(function () { self.ensureCountryOptions(); });
        }
        // Rebuild when the language changes; country names are catalog keys
        // because the head-unit WebView (Chrome 58) has no Intl.DisplayNames.
        if (select.dataset.loaded === '1' && select.dataset.loadedLang === lang) return;
        var previous = select.value;
        select.innerHTML = '';
        this.countryByCode = {};
        var rows = [];
        for (var i = 0; i < this.countries.length; i++) {
            var country = this.countries[i];
            this.countryByCode[country.code] = country;
            rows.push({ code: country.code, label: this.countryLabel(country) });
        }
        rows.sort(function (a, b) {
            try { return a.label.localeCompare(b.label, lang || undefined); }
            catch (_) { return a.label < b.label ? -1 : (a.label > b.label ? 1 : 0); }
        });
        for (var j = 0; j < rows.length; j++) {
            var opt = document.createElement('option');
            opt.value = rows[j].code;
            opt.textContent = rows[j].label + ' (' + rows[j].code + ')';
            select.appendChild(opt);
        }
        if (previous) select.value = previous;
        select.dataset.loaded = '1';
        select.dataset.loadedLang = lang;
    },

    getCountryMeta(countryCode) {
        this.ensureCountryOptions();
        var code = (countryCode || '').trim().toUpperCase();
        return (this.countryByCode && this.countryByCode[code]) || null;
    },

    countryForRegion(region) {
        var normalized = this.normalizeRegion(region);
        return this.defaultCountriesByRegion[normalized] || 'GB';
    },

    setRegionDisplay(region, countryCode) {
        var normalized = this.normalizeRegion(region);
        const regionSelect = document.getElementById('bydRegion');
        const summary = document.getElementById('bydRegionDerived');
        if (regionSelect) regionSelect.value = normalized;
        if (summary) {
            var entry = this.regionLabels[normalized];
            var label;
            if (entry && BYD && BYD.i18n) {
                label = BYD.i18n.t(entry.i18n) || entry.en;
            } else {
                label = (entry && entry.en) || normalized.toUpperCase();
            }
            var ctry = countryCode || 'GB';
            if (BYD && BYD.i18n) {
                summary.textContent = BYD.i18n.t('byd_cloud.region_derived', {
                    country: ctry, region: label
                });
            } else {
                summary.textContent = 'Country code ' + ctry + ' uses the ' + label + ' BYD server.';
            }
        }
    },

    applyCountrySelection(countryCode, region) {
        // Bail early on pages that don't render the BYD account UI (e.g. the
        // surveillance/status pages call loadStatus to fetch the configured
        // state but don't include the country/region selects).
        if (!document.getElementById('bydCountryCode')
                && !document.getElementById('bydRegion')
                && !document.getElementById('bydRegionDerived')) {
            return;
        }
        this.ensureCountryOptions();
        var meta = this.getCountryMeta(countryCode);
        if (!meta) {
            var fallbackCode = this.countryForRegion(region || 'eu');
            meta = this.getCountryMeta(fallbackCode) || this.getCountryMeta('GB');
        }
        const select = document.getElementById('bydCountryCode');
        if (select && meta) select.value = meta.code;
        this.setRegionDisplay(meta ? meta.region : this.normalizeRegion(region), meta ? meta.code : countryCode);
    },

    async loadStatus() {
        const mergeWriteVersion = this._mergeWriteVersion;
        this.ensureCountryOptions();
        this.applyCountrySelection('GB', 'eu');
        try {
            const resp = await fetch('/api/bydcloud/status');
            const data = await resp.json();
            if (data.success && data.status) {
                this.isConfigured = data.status.configured;
                const mergeReadIsCurrent = this._mergeWritesPending === 0
                    && mergeWriteVersion === this._mergeWriteVersion;
                if (mergeReadIsCurrent) {
                    const cloudPush = data.status.cloudPush || {};
                    this._cloudDataMerge = !!cloudPush.cloudDataMerge;
                    this._mergeReady = true;
                }
                this.updateStatusUI(data.status, !mergeReadIsCurrent);
                return true;
            }
        } catch (e) {
            console.warn('Failed to load BYD Cloud status:', e);
        }
        return false;
    },

    onCountryChange(countryCode) {
        var meta = this.getCountryMeta(countryCode);
        this.setRegionDisplay(meta ? meta.region : 'eu', meta ? meta.code : countryCode);
    },

    onRegionChange(region) {
        this.setRegionDisplay(region, null);
    },

    updateStatusUI(status, preserveMergeToggle) {
        const badge = document.getElementById('bydCloudBadge');
        const info = document.getElementById('bydCloudInfo');
        const clearSection = document.getElementById('bydClearSection');
        const testBtn = document.getElementById('bydTestBtn');
        const saveBtn = document.getElementById('bydSaveBtn');
        const emailInput = document.getElementById('bydEmail');
        const pwdHint = document.getElementById('bydPasswordHint');
        const pinHint = document.getElementById('bydPinHint');
        const pwdInput = document.getElementById('bydPassword');
        const pinInput = document.getElementById('bydPin');
        this.applyCountrySelection(status.countryCode, status.region);

        if (status.verified) {
            this.isConfigured = true;
            if (badge) { badge.textContent = BYD.i18n.t('surveillance.byd_badge_connected'); badge.className = 'status-badge active'; }
            if (info) {
                info.style.display = 'block';
                document.getElementById('bydVinDisplay').textContent = status.vin || '\u2014';
                document.getElementById('bydAccountDisplay').textContent = status.username || '\u2014';
            }
            if (clearSection) clearSection.style.display = 'block';
            if (testBtn) { testBtn.disabled = false; testBtn.style.color = 'var(--text-primary)'; testBtn.style.borderColor = 'var(--brand-primary)'; }
            if (emailInput) emailInput.value = status.username || '';
            if (pwdInput) pwdInput.placeholder = BYD.i18n.t('surveillance.byd_password_placeholder_keep');
            if (pinInput) pinInput.placeholder = BYD.i18n.t('surveillance.byd_pin_placeholder_keep');
            if (pwdHint) pwdHint.textContent = BYD.i18n.t('surveillance.byd_pwd_keep');
            if (pinHint) pinHint.textContent = BYD.i18n.t('surveillance.byd_pin_keep');
            if (saveBtn) saveBtn.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" style="width:16px;height:16px;"><path d="M19 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h11l5 5v11a2 2 0 0 1-2 2z"/><polyline points="17 21 17 13 7 13 7 21"/><polyline points="7 3 7 8 15 8"/></svg> ' + BYD.i18n.t('surveillance.update_credentials');
        } else {
            this.isConfigured = status.configured || false;
            if (status.configured && !status.verified) {
                if (badge) { badge.textContent = BYD.i18n.t('surveillance.byd_badge_saved'); badge.className = 'status-badge inactive'; }
            } else {
                if (badge) { badge.textContent = BYD.i18n.t('surveillance.byd_badge_not_set'); badge.className = 'status-badge inactive'; }
            }
            if (info) info.style.display = 'none';
            if (clearSection) clearSection.style.display = 'none';
            if (testBtn) { testBtn.disabled = true; testBtn.style.color = 'var(--text-muted)'; testBtn.style.borderColor = 'var(--border-default)'; }
            if (pwdInput) pwdInput.placeholder = BYD.i18n.t('surveillance.byd_pwd_placeholder');
            if (pinInput) pinInput.placeholder = '123456';
            if (pwdHint) pwdHint.textContent = BYD.i18n.t('surveillance.byd_pwd_hint');
            if (pinHint) pinHint.textContent = BYD.i18n.t('surveillance.byd_pin_hint');
            if (saveBtn) saveBtn.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" style="width:16px;height:16px;"><path d="M19 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h11l5 5v11a2 2 0 0 1-2 2z"/><polyline points="17 21 17 13 7 13 7 21"/><polyline points="7 3 7 8 15 8"/></svg> ' + BYD.i18n.t('surveillance.save_credentials');
        }

        // #1600: the BYD app took the session; OverDrive waits for the user to sign in again.
        const signedOut = !!(status.verified && status.signedOutElsewhere);
        const signedOutBanner = document.getElementById('bydSignedOutBanner');
        if (signedOutBanner) signedOutBanner.style.display = signedOut ? '' : 'none';
        if (signedOut && badge) {
            badge.textContent = BYD.i18n.t('byd_cloud.badge_signed_out');
            badge.className = 'status-badge inactive';
        }

        BYD.surveillance.config.bydCloudEnabled = status.verified || false;
        BYD.surveillance.config.di5CloudKeepAliveCloudReady =
            status.verified || false;
        BYD.surveillance.updateDeterrentUI();
        BYD.surveillance.applyDi5CloudKeepAliveUI();

        // Cloud push status
        var pushSection = document.getElementById('bydCloudPushSection');
        var mergeSection = document.getElementById('bydCloudMergeSection');
        var mergeToggle = document.getElementById('bydCloudMergeToggle');
        if (status.verified && status.cloudPush) {
            var cp = status.cloudPush;
            if (pushSection) pushSection.style.display = 'block';
            if (mergeSection) mergeSection.style.display = 'block';

            var pushBadge = document.getElementById('bydPushBadge');
            var pushAge = document.getElementById('bydPushAge');
            var pushLock = document.getElementById('bydPushLock');
            var pushSoc = document.getElementById('bydPushSoc');
            var pushCharging = document.getElementById('bydPushCharging');

            if (pushBadge) {
                if (cp.connected && cp.lastMessageAge >= 0 && cp.lastMessageAge < 120) {
                    pushBadge.textContent = BYD.i18n.t('surveillance.byd_badge_live');
                    pushBadge.className = 'status-badge active';
                } else if (cp.connected && cp.lastMessageAge >= 0 && cp.lastMessageAge < 600) {
                    pushBadge.textContent = BYD.i18n.t('surveillance.byd_badge_ok');
                    pushBadge.className = 'status-badge active';
                } else if (cp.connected && cp.lastMessageAge >= 600) {
                    pushBadge.textContent = BYD.i18n.t('surveillance.byd_badge_stale');
                    pushBadge.className = 'status-badge inactive';
                } else if (cp.connected) {
                    pushBadge.textContent = BYD.i18n.t('surveillance.byd_badge_waiting');
                    pushBadge.className = 'status-badge inactive';
                } else {
                    pushBadge.textContent = BYD.i18n.t('surveillance.byd_badge_offline');
                    pushBadge.className = 'status-badge inactive';
                }
            }

            if (pushAge) {
                if (cp.lastMessageAge >= 0) {
                    var age = cp.lastMessageAge;
                    pushAge.textContent = age < 60 ? BYD.i18n.t('surveillance.byd_age_seconds', {n: age}) : BYD.i18n.t('surveillance.byd_age_minutes', {n: Math.floor(age / 60)});
                } else {
                    pushAge.textContent = cp.connected ? BYD.i18n.t('surveillance.byd_waiting_data') : '';
                }
            }

            if (pushLock) {
                if (cp.lockState && cp.lockState !== 'unknown') {
                    var lockIcon = cp.lockState === 'locked' ? '\uD83D\uDD12' : '\uD83D\uDD13';
                    // lockState is a protocol value; show its catalog text.
                    var lockLabel = cp.lockState === 'locked' ? BYD.i18n.t('vehicle.locked')
                        : cp.lockState === 'unlocked' ? BYD.i18n.t('vehicle.unlocked') : cp.lockState;
                    pushLock.textContent = lockIcon + ' ' + lockLabel;
                } else if (cp.connected && cp.lastMessageAge < 0) {
                    pushLock.textContent = BYD.i18n.t('surveillance.byd_waiting_tbox');
                } else {
                    pushLock.textContent = '';
                }
            }
            if (pushSoc && cp.socPercent != null) {
                pushSoc.textContent = '\uD83D\uDD0B ' + cp.socPercent + '%';
            } else if (pushSoc) {
                pushSoc.textContent = '';
            }
            if (pushCharging) {
                if (cp.chargingState && cp.chargingState !== 'unknown') {
                    var chgLabel = { 'not_charging': BYD.i18n.t('surveillance.byd_charge_not_charging'), 'charging': BYD.i18n.t('surveillance.byd_charge_charging') };
                    pushCharging.textContent = '\u26A1 ' + (chgLabel[cp.chargingState] || cp.chargingState);
                } else {
                    pushCharging.textContent = '';
                }
            }

            // Merge toggle
            if (mergeToggle) {
                if (!preserveMergeToggle) {
                    mergeToggle.checked = this._cloudDataMerge;
                }
                mergeToggle.disabled = !this._mergeReady
                    || this._mergeWritesPending > 0;
            }
        } else {
            if (pushSection) pushSection.style.display = 'none';
            if (mergeSection) mergeSection.style.display = 'none';
            if (mergeToggle) mergeToggle.disabled = true;
        }
    },

    async saveCredentials() {
        const email = document.getElementById('bydEmail').value.trim();
        const password = document.getElementById('bydPassword').value.trim();
        const pin = document.getElementById('bydPin').value.trim();
        const countrySelect = document.getElementById('bydCountryCode');
        const countryMeta = this.getCountryMeta(countrySelect ? countrySelect.value : 'GB') || this.getCountryMeta('GB');
        const region = countryMeta ? countryMeta.region : 'eu';
        const saveBtn = document.getElementById('bydSaveBtn');
        // Preserve the icon + label so the finally block can restore it cleanly
        // after the request resolves; assigning .textContent strips the SVG.
        const saveBtnHtml = saveBtn ? saveBtn.innerHTML : null;

        if (!email) { this.showStatus(BYD.i18n.t('surveillance.byd_email_required'), 'error'); return; }
        if (!this.isConfigured && (!password || !pin)) {
            this.showStatus(BYD.i18n.t('surveillance.byd_pwd_pin_required'), 'error');
            return;
        }

        saveBtn.disabled = true;
        saveBtn.textContent = BYD.i18n.t('surveillance.byd_saving');
        this.showStatus(BYD.i18n.t('surveillance.byd_save_progress'), 'info');

        try {
            const body = {
                username: email,
                region: region,
                countryCode: countryMeta ? countryMeta.code : 'GB',
                language: countryMeta ? countryMeta.language : 'en'
            };
            if (password) body.password = password;
            if (pin) body.controlPin = pin;

            const controller = new AbortController();
            const timeoutId = setTimeout(function() { controller.abort(); }, 60000);

            const resp = await fetch('/api/bydcloud/setup', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(body),
                signal: controller.signal
            });
            clearTimeout(timeoutId);
            const data = await resp.json();

            if (data.success) {
                this.showStatus(BYD.i18n.t('surveillance.byd_save_verified', {vin: data.vin}), 'success');
                document.getElementById('bydPassword').value = '';
                document.getElementById('bydPin').value = '';
            } else {
                this.showStatus('\u2717 ' + (data.error || BYD.i18n.t('surveillance.byd_save_failed')), 'error');
            }
        } catch (e) {
            if (e.name === 'AbortError') {
                this.showStatus(BYD.i18n.t('surveillance.byd_request_long'), 'info');
                // The server might still be processing — wait and check
                await new Promise(function(r) { setTimeout(r, 5000); });
            } else {
                console.warn('BYD Cloud save failed:', e);
                this.showStatus('\u2717 ' + BYD.i18n.t('offline.car_unreachable'), 'error');
            }
        } finally {
            saveBtn.disabled = false;
            if (saveBtnHtml != null) saveBtn.innerHTML = saveBtnHtml;
            await this.loadStatus();
        }
    },

    /** #1600: sign OverDrive in again after the BYD app took the session (signs the app out). */
    async signInAgain() {
        const t = (k, fb) => (BYD.i18n && BYD.i18n.t ? (BYD.i18n.t(k) || fb) : fb);
        const proceed = window.BYD && BYD.utils && BYD.utils.confirmDialog
            ? await BYD.utils.confirmDialog({
                title: t('byd_cloud.sign_in_again', 'Sign in again'),
                body: t('byd_cloud.sign_in_again_confirm',
                    'BYD allows one login per account. Signing OverDrive in signs the BYD app on your phone out. Continue?'),
                confirmLabel: t('byd_cloud.sign_in_again', 'Sign in again'),
                cancelLabel: t('common.cancel', 'Cancel')
            })
            : window.confirm(t('byd_cloud.sign_in_again_confirm', 'Sign the BYD app out and sign OverDrive in?'));
        if (!proceed) return;
        const btn = document.getElementById('bydSignInAgainBtn');
        if (btn) btn.disabled = true;
        try {
            const resp = await fetch('/api/bydcloud/signin-again', { method: 'POST' });
            const data = await resp.json();
            if (data && data.success) {
                this.showStatus('\u2713 ' + (data.message || ''), 'success');
            } else {
                this.showStatus('\u2717 ' + ((data && data.error) || ''), 'error');
            }
        } catch (e) {
            console.warn('BYD Cloud sign-in failed:', e);
            this.showStatus('\u2717 ' + BYD.i18n.t('offline.car_unreachable'), 'error');
        } finally {
            if (btn) btn.disabled = false;
            await this.loadStatus();
        }
    },

    async testConnection() {
        const testBtn = document.getElementById('bydTestBtn');
        testBtn.disabled = true;
        testBtn.textContent = BYD.i18n.t('surveillance.byd_test_testing');
        this.showStatus(BYD.i18n.t('surveillance.byd_test_progress'), 'info');

        try {
            const controller = new AbortController();
            const timeoutId = setTimeout(function() { controller.abort(); }, 60000);

            const resp = await fetch('/api/bydcloud/test', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ action: 'flash_lights' }),
                signal: controller.signal
            });
            clearTimeout(timeoutId);
            const data = await resp.json();
            if (data.success) {
                this.showStatus(BYD.i18n.t('surveillance.byd_test_sent'), 'success');
            } else {
                this.showStatus('\u2717 ' + (data.error || BYD.i18n.t('surveillance.byd_test_failed')), 'error');
            }
        } catch (e) {
            if (e.name === 'AbortError') {
                this.showStatus(BYD.i18n.t('surveillance.byd_test_check_car'), 'info');
            } else {
                console.warn('BYD Cloud test failed:', e);
                this.showStatus('\u2717 ' + BYD.i18n.t('offline.car_unreachable'), 'error');
            }
        } finally {
            testBtn.disabled = false;
            testBtn.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" style="width:16px;height:16px;"><path d="M13 2L3 14h9l-1 8 10-12h-9l1-8z"/></svg> ' + BYD.i18n.t('surveillance.test_connection');
        }
    },

    async clearCredentials() {
        var t = (BYD.i18n && BYD.i18n.t) ? BYD.i18n.t.bind(BYD.i18n) : null;
        if (BYD.utils && BYD.utils.confirmDialog) {
            var ok = await BYD.utils.confirmDialog({
                title: (t && t('surveillance.byd_clear_creds_title')) || 'Clear BYD Cloud credentials?',
                body: (t && t('surveillance.byd_clear_creds_body'))
                    || 'Deterrent actions (flash lights, horn) will stop working until you set up again.',
                confirmLabel: (t && t('common.clear')) || 'Clear',
                cancelLabel: (t && t('common.cancel')) || 'Cancel',
                danger: true
            });
            if (!ok) return;
        } else if (typeof confirm === 'function') {
            if (!confirm(BYD.i18n.t('surveillance.confirm_clear_byd_creds'))) return;
        }

        try {
            await fetch('/api/bydcloud/clear', { method: 'POST' });
            this.showStatus(BYD.i18n.t('surveillance.byd_creds_cleared'), 'info');
            document.getElementById('bydEmail').value = '';
            document.getElementById('bydPassword').value = '';
            document.getElementById('bydPin').value = '';
            this.applyCountrySelection('GB', 'eu');
            const deterrentSelect = document.getElementById('deterrentAction');
            if (deterrentSelect && deterrentSelect.value !== 'silent') {
                deterrentSelect.value = 'silent';
                BYD.surveillance.updateDeterrent('silent');
            }
            await this.loadStatus();
        } catch (e) {
            console.warn('BYD Cloud clear failed:', e);
            this.showStatus('\u2717 ' + BYD.i18n.t('offline.car_unreachable'), 'error');
        }
    },

    showStatus(message, type) {
        const div = document.getElementById('bydCloudStatus');
        if (!div) return;
        div.style.display = 'block';
        div.textContent = message;
        const colors = {
            success: { bg: 'rgba(34,197,94,0.1)', border: '#22c55e', color: '#16a34a' },
            error:   { bg: 'rgba(239,68,68,0.1)', border: '#ef4444', color: '#dc2626' },
            info:    { bg: 'rgba(59,130,246,0.1)', border: '#3b82f6', color: '#2563eb' }
        };
        const c = colors[type] || colors.info;
        div.style.background = c.bg;
        div.style.borderLeft = '3px solid ' + c.border;
        div.style.color = c.color;
        if (type !== 'error') {
            setTimeout(function() { if (div.textContent === message) div.style.display = 'none'; }, 8000);
        }
    },

    togglePasswordVisibility(inputId, btn) {
        const input = document.getElementById(inputId);
        if (!input) return;
        if (input.type === 'password') {
            input.type = 'text';
            btn.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" style="width:16px;height:16px;"><path d="M17.94 17.94A10.07 10.07 0 0 1 12 20c-7 0-11-8-11-8a18.45 18.45 0 0 1 5.06-5.94M9.9 4.24A9.12 9.12 0 0 1 12 4c7 0 11 8 11 8a18.5 18.5 0 0 1-2.16 3.19m-6.72-1.07a3 3 0 1 1-4.24-4.24"/><line x1="1" y1="1" x2="23" y2="23"/></svg>';
        } else {
            input.type = 'password';
            btn.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" style="width:16px;height:16px;"><path d="M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z"/><circle cx="12" cy="12" r="3"/></svg>';
        }
    },

    async toggleCloudDataMerge(enabled) {
        const toggle = document.getElementById('bydCloudMergeToggle');
        if (!this._mergeReady || this._mergeWritesPending > 0) {
            if (toggle) toggle.checked = this._cloudDataMerge;
            return;
        }
        const previous = this._cloudDataMerge;
        this._mergeWriteVersion++;
        this._mergeWritesPending++;
        if (toggle) toggle.disabled = true;
        const run = async () => {
            // No reply or a non-JSON page: catalog text, not the browser's English error.
            const resp = await BYD.surveillance._postRequest('/api/bydcloud/settings', { cloudDataMerge: enabled });
            const data = await BYD.surveillance._readJsonReply(resp);
            if (!resp.ok || !data || data.success !== true) {
                throw new Error((data && data.error)
                    || BydCloud._bydT('byd_cloud.setting_save_failed', 'Could not save setting'));
            }
            return data;
        };
        const request = this._mergeWriteQueue.then(run, run);
        this._mergeWriteQueue = request.catch(() => {});
        try {
            await request;
            this._cloudDataMerge = !!enabled;
            if (toggle) toggle.checked = this._cloudDataMerge;
        } catch (e) {
            console.warn('Failed to update cloud data merge:', e);
            this._cloudDataMerge = previous;
            if (toggle) toggle.checked = previous;
            this.showStatus('\u2717 ' + (e && e.message
                ? e.message : this._bydT('byd_cloud.setting_save_failed', 'Could not save setting')), 'error');
        } finally {
            this._mergeWritesPending--;
            if (toggle) {
                toggle.disabled = !this._mergeReady
                    || this._mergeWritesPending > 0;
            }
        }
    }
};
