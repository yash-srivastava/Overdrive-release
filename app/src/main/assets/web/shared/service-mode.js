(function () {
    'use strict';

    // Feature id -> its checkbox, in the page's order.
    const FEATURES = {
        automations: 'smPauseAutomations',
        keymap: 'smPauseKeymap',
        proximity: 'smPauseProximity',
        roadsense: 'smPauseRoadSense',
        rear_view: 'smPauseRearView',
        widgets: 'smPauseWidgets',
        seat_positions: 'smPauseSeatPositions',
        dashcam: 'smPauseDashcam',
        vehicle_assistance: 'smPauseVehicleAssistance',
        deterrence: 'smPauseDeterrence',
        remote_communication: 'smPauseRemoteCommunication',
        voice_assistant: 'smPauseVoiceAssistant',
        navigation: 'smPauseNavigation',
        updates: 'smPauseUpdates',
        hotspot_autostart: 'smPauseHotspotAutostart'
    };
    // The keys Key Mapping knows (its own labels): code -> [i18n key, English].
    const KEYS = {
        87: ['keymap.btn_next', 'Next track'],
        88: ['keymap.btn_prev', 'Previous track'],
        289: ['keymap.btn_mode', 'Mode'],
        291: ['keymap.btn_vol_up', 'Volume up'],
        292: ['keymap.btn_vol_down', 'Volume down'],
        293: ['keymap.btn_mute', 'Mute'],
        294: ['keymap.btn_surround', 'Surround view'],
        304: ['keymap.btn_voice', 'Voice'],
        305: ['keymap.btn_rotate', 'Rotate screen'],
        313: ['keymap.btn_phone', 'Phone'],
        317: ['keymap.btn_power', 'Power'],
        302: ['keymap.btn_next_long', 'Next (long press)'],
        303: ['keymap.btn_prev_long', 'Previous (long press)'],
        306: ['keymap.btn_rotate_long', 'Rotate (long press)'],
        312: ['keymap.btn_voice_long', 'Voice (long press)']
    };
    const DEFAULT_EXIT_KEYS = [87, 87, 87, 88, 88, 88];
    // Fewer presses could end a visit by accident; the head unit takes at most 16.
    const MIN_EXIT_KEYS = 3;
    const MAX_EXIT_KEYS = 16;

    const page = {
        apps: [],
        selectedPackages: new Set(),
        // The owner's own feature picks: what a visit without Hide OverDrive pauses, kept while it forces all on.
        ownFeatures: new Set(),
        exitKeys: DEFAULT_EXIT_KEYS.slice(),
        draftKeys: null,
        mappedKeys: [],
        mappedKeysLoaded: false,
        // The last visit's apps: selected only once the app list has loaded, and only those still in it.
        presetPackages: null,
        dateInitialized: false,
        busy: false,
        statusTimer: null,
        presetTimer: null,
        // The key combo's save under way: the Simple page starts nothing before it.
        comboSaving: null,
        lastStatus: null,
        appsLoaded: false,
        // Whether an owner PIN guards the on-car exit, as the car says (null: not known).
        ownerPin: null,
        // For the Simple page (service-mode-simple.js), which claims and starts nothing before they are read.
        features: Object.keys(FEATURES),
        presetRead: null,
        preset: null,
        visitSeen: false,
        appsFailed: false,
        loadFailed: false,

        async request(path, options) {
            const response = await fetch(path, Object.assign({
                cache: 'no-store',
                credentials: 'same-origin',
                headers: { 'Content-Type': 'application/json' }
            }, options || {}));
            let data = {};
            try { data = await response.json(); } catch (_) {}
            if (!response.ok || data.success === false) {
                throw new Error(data.error || ('HTTP ' + response.status));
            }
            return data;
        },

        byId(id) { return document.getElementById(id); },

        // In the Simple interface its page is drawn, and the classic cards behind it are not: true then.
        drawSimple() {
            const simple = window.ServiceModeSimple;
            if (!simple || !simple.on()) return false;
            simple.draw();
            return true;
        },

        // Isolated value, so RTL text can't reorder dates, packages or paths.
        fill(node, template, token, value, className) {
            const parts = String(template).split(token);
            const isolated = document.createElement('bdi');
            if (className) isolated.className = className;
            isolated.textContent = value;
            node.textContent = parts[0];
            node.appendChild(isolated);
            node.appendChild(document.createTextNode(parts.slice(1).join(token)));
        },

        tk(fullKey, fallback) {
            const translated = window.BYD && BYD.i18n && typeof BYD.i18n.t === 'function'
                ? BYD.i18n.t(fullKey) : null;
            return typeof translated === 'string' && translated && translated !== fullKey
                ? translated : fallback;
        },

        t(key, fallback) { return this.tk('service_mode.' + key, fallback); },

        notify(text, type) {
            if (window.BYD && BYD.core && typeof BYD.core.toast === 'function') {
                BYD.core.toast(text, type || 'info');
            }
        },

        onLocaleChange() {
            if (this.lastStatus) this.renderStatus(this.lastStatus);
            if (this.appsLoaded) this.renderApps();
            else this.renderAppsNote(this.t('loading_apps', 'Loading installed apps…'));
            this.renderCombo();
        },

        addOneDay(dateValue) {
            const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(dateValue || ''));
            if (!match) return '';
            const date = new Date(Date.UTC(
                Number(match[1]), Number(match[2]) - 1, Number(match[3])));
            date.setUTCDate(date.getUTCDate() + 1);
            return date.toISOString().slice(0, 10);
        },

        formatDateTime(timestamp, timeZone) {
            if (!timestamp) return '';
            try {
                return new Date(timestamp).toLocaleString(document.documentElement.lang || undefined, {
                    year: 'numeric', month: 'short', day: 'numeric',
                    hour: 'numeric', minute: '2-digit',
                    timeZone: timeZone || undefined
                });
            } catch (_) {
                return new Date(timestamp).toLocaleString();
            }
        },

        // One setting row: name, optional isolated detail line, optional control.
        row(name, detail, control) {
            const row = document.createElement('div');
            row.className = 'setting-row';
            const info = document.createElement('div');
            info.className = 'setting-info';
            const title = document.createElement('div');
            title.className = 'setting-name';
            title.textContent = name;
            info.appendChild(title);
            if (detail) {
                const desc = document.createElement('div');
                desc.className = 'setting-desc';
                const isolated = document.createElement('bdi');
                isolated.className = 'sm-path';
                isolated.textContent = detail;
                desc.appendChild(isolated);
                info.appendChild(desc);
            }
            row.appendChild(info);
            if (control) {
                const holder = document.createElement('div');
                holder.className = 'setting-control';
                holder.appendChild(control);
                row.appendChild(holder);
            }
            return row;
        },

        renderAppsNote(text) {
            const container = this.byId('smApps');
            container.textContent = '';
            const note = document.createElement('div');
            note.className = 'setting-desc sm-note';
            note.textContent = text;
            container.appendChild(note);
        },

        async loadApps() {
            const container = this.byId('smApps');
            container.querySelectorAll('input[data-package]:checked').forEach(input => {
                this.selectedPackages.add(input.getAttribute('data-package'));
            });
            this.renderAppsNote(this.t('loading_apps', 'Loading installed apps…'));
            this.appsFailed = false;
            this.drawSimple();
            try {
                const data = await this.request('/api/service-mode/apps');
                this.apps = Array.isArray(data.apps) ? data.apps : [];
                this.appsLoaded = true;
                // A selection that is no longer listed can't be started.
                const listed = new Set(this.apps.map(app => app && app.package));
                if (this.presetPackages) {
                    this.presetPackages.forEach(pkg => { if (listed.has(pkg)) this.selectedPackages.add(pkg); });
                    this.presetPackages = null;
                }
                Array.from(this.selectedPackages).forEach(pkg => {
                    if (!listed.has(pkg)) this.selectedPackages.delete(pkg);
                });
                this.renderApps();
            } catch (error) {
                const text = error.message || this.t('apps_failed', 'Could not load installed apps.');
                this.renderAppsNote(text);
                this.appsFailed = true;
                if (!this.drawSimple()) this.notify(text, 'error');
            }
        },

        renderApps() {
            const container = this.byId('smApps');
            container.textContent = '';
            if (this.drawSimple()) return;
            if (!this.apps.length) {
                this.renderAppsNote(this.t('no_apps', 'No eligible user-installed launchable apps were found.'));
                return;
            }
            this.apps.forEach(app => {
                if (!app || !app.package) return;
                const toggle = document.createElement('label');
                toggle.className = 'toggle-switch';
                const checkbox = document.createElement('input');
                checkbox.type = 'checkbox';
                checkbox.setAttribute('data-package', app.package);
                checkbox.setAttribute('aria-label', app.label || app.package);
                checkbox.checked = this.selectedPackages.has(app.package);
                checkbox.addEventListener('change', () => {
                    if (checkbox.checked) this.selectedPackages.add(app.package);
                    else this.selectedPackages.delete(app.package);
                });
                const slider = document.createElement('span');
                slider.className = 'toggle-slider';
                toggle.appendChild(checkbox);
                toggle.appendChild(slider);
                container.appendChild(this.row(app.label || app.package, app.package, toggle));
            });
        },

        // ---- Hide OverDrive ----

        hidden() { return this.byId('smHideOverDrive').checked; },

        keepChoice() {
            return {
                dashcam: this.byId('smKeepDashcam').checked,
                cabin_audio: this.byId('smKeepCabinAudio').checked,
                alerts: this.byId('smKeepAlerts').checked
            };
        },

        // While Hide OverDrive is on, every feature but a kept dashcam shows as paused and can't be changed;
        // off, the owner's picks.
        applyHideState() {
            const on = this.hidden();
            this.byId('smHideOptions').hidden = !on;
            this.byId('smHideToggleRow').classList.toggle('sm-last', !on);
            this.byId('smFeaturesHiddenNote').hidden = !on;
            Object.keys(FEATURES).forEach(feature => {
                const box = this.byId(FEATURES[feature]);
                if (on) {
                    box.checked = feature !== 'dashcam' || !this.byId('smKeepDashcam').checked;
                    box.disabled = true;
                } else {
                    box.checked = this.ownFeatures.has(feature);
                    box.disabled = false;
                }
            });
        },

        onFeatureChange(feature, box) {
            if (box.disabled) return;
            if (box.checked) this.ownFeatures.add(feature);
            else this.ownFeatures.delete(feature);
        },

        async loadPreset() {
            let preset = {};
            this.presetRead = null;
            try {
                const data = await this.request('/api/service-mode/preset');
                preset = data.preset || {};
                this.ownerPin = typeof data.ownerPin === 'boolean' ? data.ownerPin : null;
                this.presetRead = true;
                this.preset = preset;
            } catch (_) {
                // The defaults below.
                this.presetRead = false;
            }
            const keep = preset.keep || {};
            this.byId('smHideOverDrive').checked = preset.hidden === true;
            this.byId('smKeepDashcam').checked = keep.dashcam !== false;
            this.byId('smKeepCabinAudio').checked = keep.cabin_audio === true;
            this.byId('smKeepAlerts').checked = keep.alerts !== false;
            this.ownFeatures = new Set((preset.disabledFeatures || []).filter(f => FEATURES[f]));
            // Shown selected (and so sent) only once the list loads: see loadApps.
            this.presetPackages = (preset.hiddenPackages || []).slice();
            this.exitKeys = this.validKeys(preset.exitKeys) ? preset.exitKeys.slice() : DEFAULT_EXIT_KEYS.slice();
            this.applyHideState();
            this.renderCombo();
            // A status shown before this answer came gets its combo note too.
            if (this.lastStatus) this.renderStatus(this.lastStatus);
        },

        // The Hide OverDrive choices are what Telegram's /service on starts from: saved as they change.
        savePresetSoon() {
            if (this.presetTimer) window.clearTimeout(this.presetTimer);
            this.presetTimer = window.setTimeout(() => {
                this.presetTimer = null;
                this.request('/api/service-mode/preset', {
                    method: 'POST',
                    body: JSON.stringify({ hidden: this.hidden(), keep: this.keepChoice() })
                }).then(data => this.adopt(data.preset, ['hidden', 'keep'])).catch(error => {
                    this.notify(error.message || this.t('hide_preset_failed', 'Could not save the Hide OverDrive choice.'), 'error');
                });
            }, 400);
        },

        // Only what this page saved: the rest of the answer may be another device's, not shown here yet.
        adopt(saved, names) {
            if (this.preset && saved) names.forEach(name => { this.preset[name] = saved[name]; });
        },

        validKeys(keys) {
            return Array.isArray(keys) && keys.length >= 1 && keys.length <= MAX_EXIT_KEYS
                && keys.every(code => Number.isInteger(code) && code >= 1 && code <= 1000);
        },

        keyName(code) {
            const known = KEYS[code];
            if (known) return this.tk(known[0], known[1]);
            return this.t('hide_combo_key', 'Key {code}').split('{code}').join(String(code));
        },

        // [87,87,87,88] -> chips "Next track ×3", "Previous track"; runs of one key collapse into one chip.
        renderKeys(container, keys) {
            container.textContent = '';
            let i = 0;
            while (i < keys.length) {
                let run = 1;
                while (i + run < keys.length && keys[i + run] === keys[i]) run++;
                const chip = document.createElement('bdi');
                chip.className = 'sm-key';
                chip.textContent = this.keyName(keys[i]);
                if (run > 1) {
                    const count = document.createElement('span');
                    count.className = 'sm-key-count';
                    count.textContent = '×' + run;
                    chip.appendChild(count);
                }
                container.appendChild(chip);
                i += run;
            }
        },

        renderCombo() {
            this.renderKeys(this.byId('smExitCombo'), this.exitKeys);
            // No owner PIN: the combo alone ends a visit, so the page asks for one (only when the car says so).
            this.byId('smComboPinNote').hidden = this.ownerPin !== false;
            if (this.draftKeys) this.renderKeys(this.byId('smComboDraft'), this.draftKeys);
            this.renderKeyPicker();
        },

        // The keys Key Mapping knows, then any other key the owner mapped there.
        renderKeyPicker() {
            const select = this.byId('smComboKey');
            const chosen = select.value;
            select.textContent = '';
            const codes = Object.keys(KEYS).map(Number);
            this.mappedKeys.forEach(code => { if (codes.indexOf(code) < 0) codes.push(code); });
            codes.forEach(code => {
                const option = document.createElement('option');
                option.value = String(code);
                option.textContent = this.keyName(code);
                select.appendChild(option);
            });
            if (chosen) select.value = chosen;
        },

        // Read when the editor first opens, not with the page: Key Mapping's config read also checks its service.
        async loadMappedKeys() {
            this.mappedKeysLoaded = true;
            try {
                const data = await this.request('/api/keymap/config');
                const codes = [];
                (data.bindings || []).forEach(binding => {
                    const code = binding && Number(binding.keycode);
                    if (Number.isInteger(code) && code >= 1 && code <= 1000 && codes.indexOf(code) < 0) codes.push(code);
                });
                this.mappedKeys = codes;
            } catch (_) {
                this.mappedKeys = [];
            }
            this.renderKeyPicker();
        },

        editCombo(open) {
            this.draftKeys = open ? this.exitKeys.slice() : null;
            this.byId('smComboEditor').hidden = !open;
            this.byId('smComboEdit').hidden = open;
            if (open) this.renderKeys(this.byId('smComboDraft'), this.draftKeys);
            if (open && !this.mappedKeysLoaded) this.loadMappedKeys();
            this.drawSimple();
            if (open) this.revealAboveStartBar(this.byId('smComboSave'));
        },

        // Scrolls [element] up until it clears the floating Start bar (and, on a phone, the bottom nav under it).
        // By hand: the car's Chrome 74 ignores scroll margins in scrollIntoView here.
        revealAboveStartBar(element) {
            // Simple has no Start bar: a phone's bottom nav, else nothing.
            const start = this.byId('smStartBar');
            const bar = start && start.offsetHeight ? start : document.querySelector('.app-bottom-nav');
            const limit = (bar && bar.offsetHeight ? bar.getBoundingClientRect().top : window.innerHeight) - 24;
            const overlap = element.getBoundingClientRect().bottom - limit;
            if (overlap <= 0) return;
            let scroller = element.parentElement;
            while (scroller && scroller !== document.body) {
                const overflow = window.getComputedStyle(scroller).overflowY;
                if ((overflow === 'auto' || overflow === 'scroll') && scroller.scrollHeight > scroller.clientHeight) break;
                scroller = scroller.parentElement;
            }
            if (scroller && scroller !== document.body) scroller.scrollTop += overlap;
            else window.scrollBy(0, overlap);
        },

        changeDraft(change) {
            if (!this.draftKeys) return;
            change(this.draftKeys);
            this.renderKeys(this.byId('smComboDraft'), this.draftKeys);
        },

        async saveCombo() {
            const keys = this.draftKeys || [];
            if (keys.length < MIN_EXIT_KEYS) {
                this.notify(this.t('hide_combo_too_short', 'Use at least 3 presses so the visit can\'t end by accident.'), 'error');
                return;
            }
            if (keys.length > MAX_EXIT_KEYS) {
                this.notify(this.t('hide_combo_too_long', 'Use at most 16 presses.'), 'error');
                return;
            }
            this.byId('smComboSave').disabled = true;
            try {
                const data = await this.request('/api/service-mode/preset', {
                    method: 'POST',
                    body: JSON.stringify({ exitKeys: keys })
                });
                const saved = data.preset && data.preset.exitKeys;
                this.adopt(data.preset, ['exitKeys']);
                this.exitKeys = this.validKeys(saved) ? saved.slice() : keys.slice();
                this.editCombo(false);
                this.renderCombo();
                this.notify(this.t('hide_combo_saved', 'On-car exit saved.'), 'success');
            } catch (error) {
                this.notify(error.message || this.t('hide_combo_failed', 'Could not save the on-car exit.'), 'error');
            } finally {
                this.byId('smComboSave').disabled = false;
            }
        },

        // status.home: {state, stockHome} from OverDrive Launcher's bundle. state says what the visit has done with
        // HOME (none, handing, handed, kept, restoring, deferred); stockHome whether BYD's own home has it now.
        homeLabel(home, back) {
            const state = home ? home.state : '';
            if (state === 'kept') {
                return this.t('hide_home_kept', 'OverDrive Launcher: this car has no other home screen');
            }
            if (state === 'handing') return this.t('hide_home_overdrive', 'OverDrive Launcher, not handed over yet');
            if (state === 'restoring') return this.t('hide_home_restoring', 'OverDrive Launcher coming back, retrying');
            if (state === 'deferred') {
                return this.t('hide_home_deferred', 'OverDrive Launcher is off; it comes back when it is turned on');
            }
            if (home && home.stockHome === true) return this.t('hide_home_byd', 'BYD\'s home screen');
            if (home && home.stockHome === false) {
                return back ? this.t('hide_home_overdrive_back', 'OverDrive Launcher')
                    : this.t('hide_home_overdrive', 'OverDrive Launcher, not handed over yet');
            }
            return this.t('hide_home_unknown', 'Not known yet');
        },

        keptLabel(keep) {
            const kept = [];
            if (keep.dashcam) kept.push(this.t('hide_keep_dashcam', 'Dashcam while driven'));
            if (keep.cabin_audio) kept.push(this.t('hide_keep_cabin_audio', 'Cabin audio'));
            if (keep.alerts) kept.push(this.t('hide_keep_alerts', 'Phone alerts'));
            return kept.length ? kept.join(', ') : this.t('hide_kept_none', 'Nothing');
        },

        // status.cluster: "stock" (the car's own) or "overdrive" (a takeover of OverDrive's still closing).
        clusterLabel(cluster) {
            if (cluster === 'stock') return this.t('hide_cluster_stock', 'BYD\'s own');
            if (cluster === 'overdrive') return this.t('hide_cluster_overdrive', 'OverDrive\'s, still closing');
            return this.t('hide_home_unknown', 'Not known yet');
        },

        // What a hidden visit shows: OverDrive hidden, its icon checked off, who has HOME, what it keeps, the exit.
        // While it ends, the same rows say what is back yet.
        renderHiddenRows(details, status) {
            const keep = status.keep || {};
            const back = !!status.restoring;
            details.appendChild(this.row(this.t('hide_status_overdrive', 'OverDrive'), back
                ? this.t('hide_status_returning', 'Coming back')
                : this.t('hide_status_hidden', 'Hidden on the car')));
            let icon;
            if (back) {
                icon = status.entryHidden ? this.t('hide_status_icon_not_back', 'Not back yet, retrying')
                    : this.t('hide_status_icon_back', 'Back');
            } else {
                icon = status.entryHidden ? this.t('hide_status_icon_hidden', 'Hidden (checked)')
                    : this.t('hide_status_icon_pending', 'Not hidden yet, retrying');
            }
            details.appendChild(this.row(this.t('hide_status_icon', 'Icon'), icon));
            details.appendChild(this.row(this.t('hide_status_home', 'Home screen'), this.homeLabel(status.home, back)));
            details.appendChild(this.row(this.t('hide_status_kept', 'Kept'), this.keptLabel(keep)));
            if (back) return;
            details.appendChild(this.row(this.t('hide_status_cluster', 'Cluster'), this.clusterLabel(status.cluster)));
            const exit = this.row(this.t('hide_combo', 'On-car exit'));
            const chips = document.createElement('div');
            chips.className = 'sm-combo';
            this.renderKeys(chips, this.exitKeys);
            exit.querySelector('.setting-info').appendChild(chips);
            if (this.ownerPin === false) {
                const note = document.createElement('div');
                note.className = 'setting-desc';
                note.textContent = this.t('hide_combo_no_pin', 'Set an owner PIN so the combo can\'t end the visit by accident.');
                exit.querySelector('.setting-info').appendChild(note);
            }
            details.appendChild(exit);
        },

        featureLabels() {
            return {
                automations: this.t('feature_automations', 'Automations'),
                keymap: this.t('feature_keymap', 'Key Mapping'),
                proximity: this.t('feature_proximity', 'Proximity'),
                roadsense: this.t('feature_roadsense', 'RoadSense'),
                rear_view: this.t('feature_rear_view', 'Rear view in reverse'),
                widgets: this.t('feature_widgets', 'Widgets'),
                seat_positions: this.t('feature_seat_positions', 'Seat Positions'),
                dashcam: this.t('feature_dashcam', 'Dashcam while driving'),
                vehicle_assistance: this.t('feature_vehicle_assistance', 'Startup assistance'),
                deterrence: this.t('feature_deterrence', 'Deterrence'),
                remote_communication: this.t('feature_remote_communication', 'Remote voice & cabin audio'),
                voice_assistant: this.t('feature_voice_assistant', 'Voice Assistant'),
                navigation: this.t('feature_navigation', 'Navigation & trip guidance'),
                updates: this.t('feature_updates', 'App updates'),
                hotspot_autostart: this.t('feature_hotspot_autostart', 'Hotspot auto-start')
            };
        },

        renderStatus(status) {
            this.lastStatus = status;
            if (status.active || status.restoring) this.visitSeen = true;
            if (this.drawSimple()) return;
            const active = !!status.active;
            const restoring = !!status.restoring;
            const hidden = !!status.hidden;
            const packages = status.hiddenPackages || [];
            const features = status.disabledFeatures || [];

            this.byId('smHero').className = 'r-hero sm-hero' + (active || restoring ? '' : ' is-off');
            const badge = this.byId('smStatusBadge');
            badge.className = 'status-badge r-hero-ctl ' + (active ? 'active'
                : (restoring && status.lastError ? 'errored' : 'inactive'));
            badge.textContent = active ? this.tk('status.on', 'ON')
                : (restoring ? this.t('badge_restoring', 'Restoring') : this.tk('status.off', 'OFF'));

            const title = this.byId('smStatusTitle');
            const meta = this.byId('smStatusMeta');
            if (active) {
                title.textContent = hidden
                    ? this.t('hide_status_active', 'Service Mode is active, OverDrive hidden')
                    : this.t('status_active', 'Service Mode is active');
                this.fill(meta, this.t('status_until', 'Automatic restoration: {date}'), '{date}',
                    this.formatDateTime(status.endsAtEpochMs, status.timeZoneId));
            } else if (restoring) {
                title.textContent = this.t('status_restoring', 'Restoring apps and features…');
                meta.textContent = this.t('status_restoring_desc', 'OverDrive\'s background service is retrying any item that has not yet been restored.');
            } else {
                title.textContent = this.t('status_inactive', 'Service Mode is off');
                meta.textContent = this.t('hero_desc', 'Temporarily hide selected third-party apps during a dealer visit. OverDrive stays on the car unless you turn on Hide OverDrive.');
            }

            const labels = this.featureLabels();
            this.byId('smStats').hidden = !active;
            this.byId('smStatApps').textContent = String(packages.length);
            this.byId('smStatFeatures').textContent = features.length
                ? features.map(feature => labels[feature] || feature).join(', ')
                : this.tk('common.none', 'None');

            this.byId('smActiveCard').hidden = !(active || restoring);
            const details = this.byId('smActiveDetails');
            details.textContent = '';
            if (hidden) this.renderHiddenRows(details, status);
            packages.forEach(pkg => details.appendChild(this.row(pkg)));

            const errorBox = this.byId('smRestoreError');
            errorBox.hidden = !status.lastError;
            errorBox.querySelector('.info-note').textContent = status.lastError || '';

            // The ADB rescue: for hidden apps, and for a hidden visit (it also brings OverDrive's own icon back), which
            // writes no Downloads copy.
            const hint = this.byId('smRecoveryHint');
            hint.hidden = !(status.enabled && (packages.length || hidden));
            this.fill(hint.querySelector('.info-note'), hidden
                ? this.t('manual_recovery_hidden',
                    'If OverDrive can\'t end the visit itself, or is uninstalled before restoration, use a trusted ADB shell to run {command}.')
                : this.t('manual_recovery',
                    'If OverDrive is uninstalled before restoration, use a trusted ADB shell to run {command}. Do not execute the editable Downloads copy.'),
                '{command}', 'sh ' + (status.rescueScriptPath || '/data/local/tmp/overdrive-service-mode-rescue.sh'), 'sm-path');

            this.byId('smEndActions').hidden = !active;
            this.byId('smEndDesc').hidden = hidden;
            this.byId('smEndDescHidden').hidden = !hidden;
            this.byId('smEndButton').disabled = this.busy;
            const setupVisible = !active && !restoring;
            this.byId('smSetup').hidden = !setupVisible;
            this.byId('smStartBar').hidden = !setupVisible;
        },

        async loadStatus() {
            const status = await this.request('/api/service-mode/status');
            const date = this.byId('smEndDate');
            if (status.serverLocalDate) {
                date.min = status.serverLocalDate;
                if (!this.dateInitialized) {
                    date.value = this.addOneDay(status.serverLocalDate);
                    this.dateInitialized = true;
                } else if (!date.value || date.value < status.serverLocalDate) {
                    date.value = this.addOneDay(status.serverLocalDate);
                }
            }
            this.renderStatus(status);
            this.syncStatusTimer(status);
        },

        syncStatusTimer(status) {
            const shouldPoll = !!(status && (status.active || status.restoring));
            if (shouldPoll && !this.statusTimer) {
                this.statusTimer = window.setInterval(() => {
                    if (!this.busy) this.loadStatus().catch(() => {});
                }, 15000);
            } else if (!shouldPoll && this.statusTimer) {
                window.clearInterval(this.statusTimer);
                this.statusTimer = null;
            }
        },

        setBusy(value) {
            this.busy = value;
            this.byId('smStartButton').disabled = value;
            this.byId('smEndButton').disabled = value;
            this.byId('smRefreshApps').disabled = value;
            this.drawSimple();
        },

        // Hiding OverDrive takes it off the car's screen, this page too when it is open there: ask first.
        async confirmHide() {
            if (!(window.BYD && BYD.utils && typeof BYD.utils.confirmDialog === 'function')) return true;
            return BYD.utils.confirmDialog({
                title: this.t('hide_confirm_title', 'Hide OverDrive now?'),
                body: this.t('hide_confirm_body', 'OverDrive leaves the car\'s screens until the visit ends. End it here, with /service off on Telegram, or with the key combo on the car.'),
                confirmLabel: this.t('hide_confirm_start', 'Hide and start')
            });
        },

        async start() {
            const endDate = this.byId('smEndDate').value;
            if (!/^\d{4}-\d{2}-\d{2}$/.test(endDate)) {
                this.notify(this.t('choose_end_date', 'Choose a valid end date.'), 'error');
                return;
            }

            const hidden = this.hidden();
            if (hidden && !(await this.confirmHide())) return;
            // The owner's own picks: Hide OverDrive pauses everything anyway, and they stay saved for later.
            const disabledFeatures = Object.keys(FEATURES).filter(feature => this.ownFeatures.has(feature));

            const payload = {
                endDate: endDate,
                hiddenPackages: Array.from(this.selectedPackages),
                disabledFeatures: disabledFeatures,
                hidden: hidden,
                keep: this.keepChoice()
            };

            this.setBusy(true);
            this.notify(this.t('starting', 'Starting Service Mode…'), 'info');
            try {
                const result = await this.request('/api/service-mode/start', {
                    method: 'POST',
                    body: JSON.stringify(payload)
                });
                if (!result.success) throw new Error(result.error || 'Could not start Service Mode.');
                this.notify(this.t('started', 'Service Mode started.'), 'success');
                await this.loadStatus();
            } catch (error) {
                this.notify(error.message || this.t('start_failed', 'Could not start Service Mode.'), 'error');
                try { await this.loadStatus(); } catch (_) {}
            } finally {
                this.setBusy(false);
            }
        },

        async end() {
            this.setBusy(true);
            this.notify(this.t('status_restoring', 'Restoring apps and features…'), 'info');
            try {
                const result = await this.request('/api/service-mode/end', {
                    method: 'POST',
                    body: JSON.stringify({ reason: 'phone' })
                });
                if (!result.success) throw new Error(result.error || 'Restoration is still pending.');
                this.notify(this.t('ended', 'Service Mode ended. Apps and features have been restored.'), 'success');
                await this.loadStatus();
            } catch (error) {
                this.notify(error.message || this.t('end_failed', 'Could not restore everything yet.'), 'error');
                try { await this.loadStatus(); } catch (_) {}
            } finally {
                this.setBusy(false);
            }
        },

        async load() {
            this.loadFailed = false;
            try {
                // The preset first: its apps are selected once the list arrives.
                await Promise.all([this.loadStatus(), this.loadPreset().then(() => this.loadApps())]);
            } catch (error) {
                this.loadFailed = true;
                if (!this.drawSimple()) this.notify(error.message || this.t('start_failed', 'Could not start Service Mode.'), 'error');
            }
            // loadStatus owns the one polling timer; never lose its handle.
        },

        async init() {
            if (window.BYD && BYD.i18n && typeof BYD.i18n.onChange === 'function') {
                BYD.i18n.onChange(() => this.onLocaleChange());
            }
            this.byId('smStartButton').addEventListener('click', () => this.start());
            this.byId('smEndButton').addEventListener('click', () => this.end());
            this.byId('smRefreshApps').addEventListener('click', () => this.loadApps());
            Object.keys(FEATURES).forEach(feature => {
                const box = this.byId(FEATURES[feature]);
                box.addEventListener('change', () => this.onFeatureChange(feature, box));
            });
            this.byId('smHideOverDrive').addEventListener('change', () => {
                this.applyHideState();
                this.savePresetSoon();
            });
            ['smKeepDashcam', 'smKeepCabinAudio', 'smKeepAlerts'].forEach(id => {
                this.byId(id).addEventListener('change', () => {
                    this.applyHideState();
                    this.savePresetSoon();
                });
            });
            this.byId('smComboEdit').addEventListener('click', () => this.editCombo(true));
            this.byId('smComboCancel').addEventListener('click', () => this.editCombo(false));
            this.byId('smComboAdd').addEventListener('click', () => {
                const code = Number(this.byId('smComboKey').value);
                if (!Number.isInteger(code)) return;
                this.changeDraft(keys => { if (keys.length < MAX_EXIT_KEYS) keys.push(code); });
            });
            this.byId('smComboUndo').addEventListener('click', () => this.changeDraft(keys => { keys.pop(); }));
            this.byId('smComboDefault').addEventListener('click', () => this.changeDraft(keys => {
                keys.length = 0;
                DEFAULT_EXIT_KEYS.forEach(code => keys.push(code));
            }));
            this.byId('smComboSave').addEventListener('click', () => { this.comboSaving = this.saveCombo(); });
            this.renderCombo();
            await this.load();
        }
    };

    window.ServiceMode = page;
    document.addEventListener('DOMContentLoaded', () => page.init());
})();
