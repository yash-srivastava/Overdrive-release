/**
 * Simple interface of the Service Mode page (#1944): one date and one button, the rest under Options; during a visit,
 * what the car has done and the button that ends it. service-mode.js reads and holds the data, and keeps its cards
 * for classic and Advanced, where nothing here runs. Chrome 58: no optional chaining, no flex gap.
 */
(function () {
    'use strict';
    const P = window.ServiceMode;
    const svg = (paths) => '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' + paths + '</svg>';
    const ICONS = {
        ok: svg('<path d="M20 6 9 17l-5-5"/>'),
        wait: svg('<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/>'),
        off: svg('<circle cx="12" cy="12" r="9"/><path d="M8 12h8"/>'),
        shield: svg('<path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/>'),
        hidden: svg('<path d="M10.7 5.1A10 10 0 0 1 22 12a13 13 0 0 1-1.7 2.7M6.6 6.6A13 13 0 0 0 2 12a10 10 0 0 0 15.4 5.4M9.9 9.9a3 3 0 0 0 4.2 4.2M2 2l20 20"/>'),
        paused: svg('<circle cx="12" cy="12" r="10"/><path d="M10 15V9M14 15V9"/>'),
        back: svg('<path d="M3 12a9 9 0 1 0 3-6.7L3 8"/><path d="M3 3v5h5"/>')
    };
    // leave: only pause, OverDrive stays on the screen. picked: what pauses is a saved choice, "nothing but the apps"
    // included. Both null until the last visit's choices are read.
    // appsOnly: what Leave was before it was turned off here, so that turning it on again pauses nothing more.
    let leave = null, picked = null, appsOnly = false, form = '', saving = Promise.resolve();
    let optionsOpen = false, appsOpen = false, detailsOpen = false, shown = false, reading;

    const $ = (id) => document.getElementById(id);
    const on = () => document.documentElement.getAttribute('data-od-ui') === 'simple';
    const ts = (key, vars) => BYD.i18n.t('service_mode.simple.' + key, vars) || '';
    const show = (id, yes) => { $(id).hidden = !yes; };
    const unreachable = () => P.tk('remote_access.simple_unreachable', '');
    const toast = (error, fallback) => P.notify(error instanceof TypeError ? unreachable() : error.message || fallback, 'error');
    /** Where the page now says what the tap did not know. */
    const changed = () => P.notify(ts('changed'), 'info');

    /** plural() has no English fallback for a language the sheets have not reached yet; t() has. */
    function count(key, n) {
        const text = BYD.i18n.plural('service_mode.simple.' + key, n);
        return text === 'service_mode.simple.' + key ? ts(key + (n === 1 ? '.one' : '.other'), { count: n }) : text;
    }

    function make(tag, text, className) {
        const node = document.createElement(tag);
        if (className) node.className = className;
        node.textContent = text;
        return node;
    }

    /** A refresh every 15 s finds the same thing: what did not change is left alone. */
    function rebuild(id, facts, build) {
        const box = $(id), key = JSON.stringify([document.documentElement.lang, facts]);
        if (box._key === key) return;
        box._key = key;
        box.textContent = '';
        build(box);
    }

    /** For a live region: the same words written again are read out again. */
    const say = (id, text) => rebuild(id, text, (box) => { box.textContent = text; });

    function draw() {
        if (!on()) return;
        const st = P.lastStatus, visit = !!st && !!(st.active || st.restoring);
        // The apps a visit hides leave the list: read it, and the choices, again once they are back.
        if (P.visitSeen && st && !visit && P.presetRead !== false) {
            P.visitSeen = false;
            reading = reread();
        }
        const failed = !visit && (st ? P.presetRead === false : P.loadFailed);
        const setup = !!st && !visit && !failed && P.presetRead !== null;
        show('svWait', !visit && !setup && !failed);
        show('svFail', failed);
        ['svMain', 'svSentry'].forEach((id) => show(id, setup));
        show('svOptions', setup && P.presetRead === true);
        show('svVisit', visit);
        show('svDetails', visit && !st.restoring);
        if (visit) drawVisit(st);
        else if (setup) drawSetup(st);
    }

    // ---------------------------------------------------------------- the car's saved choices

    /** Starts again from them. */
    function reread() {
        P.selectedPackages.clear();
        leave = picked = null;
        appsOnly = false;
        return P.loadPreset().then(() => P.loadApps());
    }

    const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);
    const saved = (p) => [p.hidden, p.keep, p.hiddenPackages, p.disabledFeatures, p.exitKeys];

    /** The visit as the car has it now; null (said) when it can't be read or, with [choices], they changed elsewhere. */
    async function fresh(choices) {
        P.setBusy(true);
        try {
            await saves();
            const answers = await Promise.all([P.loadStatus(), choices && P.request('/api/service-mode/preset')]);
            if (!choices || same(saved(answers[1].preset), saved(P.preset))) return P.lastStatus;
            await reread();
            changed();
        } catch (error) {
            toast(error, unreachable());
        } finally {
            P.setBusy(false);
        }
        return null;
    }

    /** Every save under way, the key combo's too. */
    const saves = () => Promise.all([saving, P.comboSaving]);

    /** A choice is saved as it changes, for Telegram's /service on too. Not saved: [undo] shows the car's again. */
    function save(changes, undo) {
        saving = saving.then(() => {
            const body = changes();
            return P.request('/api/service-mode/preset', { method: 'POST', body: JSON.stringify(body) })
                .then((data) => P.adopt(data.preset, Object.keys(body)));
        }).catch((error) => {
            // To what the car has, not to the opposite: a second tap may have come before this answer.
            undo();
            draw();
            toast(error, P.t('hide_preset_failed', ''));
        });
    }

    // ---------------------------------------------------------------- before a visit

    const DAYS = { today: 0, tomorrow: 1, week: 7 };
    const when = () => Object.keys(DAYS).filter((id) => $('svDay_' + id).checked)[0] || 'pick';

    /** [day] (YYYY-MM-DD, the car's calendar) plus [n] days. */
    function plus(day, n) {
        const at = new Date(day + 'T00:00:00Z');
        at.setUTCDate(at.getUTCDate() + n);
        return at.toISOString().slice(0, 10);
    }

    /** The last day of the visit, or '' when the one picked is not one the car takes. */
    function lastDay(st) {
        const today = st.serverLocalDate || '';
        if (!/^\d{4}-\d{2}-\d{2}$/.test(today)) return '';
        if (when() !== 'pick') return plus(today, DAYS[when()]);
        const day = $('svDate').value;
        return /^\d{4}-\d{2}-\d{2}$/.test(day) && day >= today && day <= plus(today, 365) ? day : '';
    }

    function dayName(at, timeZone, today) {
        const options = { weekday: 'long', month: 'short', day: 'numeric', timeZone: timeZone };
        try {
            // The year there, not UTC's: the end of Dec 31 is already January in UTC, west of it.
            if (at.toLocaleDateString('en-US', { year: 'numeric', timeZone: timeZone }) !== String(today || '').slice(0, 4)) options.year = 'numeric';
            return at.toLocaleDateString(document.documentElement.lang || undefined, options);
        } catch (_) {
            return P.formatDateTime(at.getTime());
        }
    }
    const dayText = (day, st) => dayName(new Date(day + 'T12:00:00Z'), 'UTC', st.serverLocalDate);

    const dashcamKept = () => (leave && picked ? !P.ownFeatures.has('dashcam') : P.byId('smKeepDashcam').checked);
    /** Only pause: the owner's own picks when there are some, else everything but a kept dashcam. */
    const toPause = () => P.features.filter((f) => (picked ? P.ownFeatures.has(f) : f !== 'dashcam' || !dashcamKept()));
    /** Parked, Sentry records in every visit; its screen, horn and lights pause with Deterrence. */
    const sentry = (paused) => {
        const quiet = paused.indexOf('deterrence') >= 0;
        return ts(quiet ? 'sentry_quiet' : 'sentry');
    };
    const everything = (list) => P.features.every((f) => f === 'dashcam' || list.indexOf(f) >= 0);
    // The last visit's apps count once the list says they are still there: a start without them would forget them.
    const appsMissing = () => !!(P.presetPackages && P.presetPackages.length);
    // An empty list may be a car that is not ready: said, but no app left is possible too.
    const appsGone = () => P.appsLoaded && !P.apps.length && !!P.preset && P.preset.hiddenPackages.length > 0;
    const nothing = () => !!leave && !toPause().length && !P.selectedPackages.size && !appsMissing();
    const ready = () => P.presetRead === true && !appsMissing() && !nothing() && !P.busy;

    function drawSetup(st) {
        // Saved apps without Hide and without picks: the last visit paused nothing, and the next one pauses nothing.
        if (picked === null && P.presetRead === true) picked = P.ownFeatures.size > 0 || (!P.hidden() && P.preset.hiddenPackages.length > 0);
        if (leave === null && P.presetRead === true) {
            leave = !P.hidden() && !!(P.ownFeatures.size || P.selectedPackages.size || P.preset.hiddenPackages.length);
        }
        const day = lastDay(st), pauses = leave ? toPause() : P.features;
        const what = nothing() ? 'pause' : kind({ hidden: !leave, disabledFeatures: pauses });
        $('svWhat').textContent = ts(!leave ? 'hide_desc' : everything(pauses) ? 'pause_desc' : pauses.length ? 'pause_own' : 'pause_none');
        $('svSentryText').textContent = sentry(pauses);
        $('svStart').textContent = verb(what);
        $('svStart').disabled = !ready() || !day;
        if (day) P.fill($('svBack'), ts(what === 'hide' ? 'back_at' : what === 'pause' ? 'resumes_at' : 'apps_back_at'), '{date}', dayText(day, st), 'sv-day');
        else $('svBack').textContent = ts('choose_date');
        $('svDate').min = st.serverLocalDate || '';
        $('svDate').max = st.serverLocalDate ? plus(st.serverLocalDate, 365) : '';
        show('svDateRow', when() === 'pick');
        say('svAppsFailText', ts(appsGone() ? 'apps_gone' : 'apps_unread'));
        show('svAppsFail', (P.appsFailed && appsMissing()) || appsGone());

        const apps = P.selectedPackages.size;
        const facts = [ts(dashcamKept() ? 'dashcam_kept' : 'dashcam_paused')];
        if (!leave && P.byId('smKeepAlerts').checked) facts.push(ts('messages'));
        if (!leave && P.byId('smKeepCabinAudio').checked) facts.push(ts('sound_kept'));
        if (!appsMissing()) facts.push(apps ? count('apps_hidden', apps) : ts('no_app'));
        rebuild('svSummary', facts, (box) => facts.forEach((fact, i) => {
            if (i) box.appendChild(document.createTextNode(' · '));
            box.appendChild(make('bdi', fact));
        }));
        fold('svOptions', optionsOpen);
        fold('svApps', appsOpen);
        $('svDashcam').checked = dashcamKept();
        $('svAlerts').checked = P.byId('smKeepAlerts').checked;
        $('svSound').checked = P.byId('smKeepCabinAudio').checked;
        $('svLeave').checked = !!leave;
        // What only a hidden visit has.
        ['svAlertsRow', 'svSoundRow', 'svKeysRow', 'svFinds'].forEach((id) => show(id, !leave));
        show('svEditor', !leave);
        $('svAppsValue').textContent = appsMissing() ? '' : apps ? count('apps', apps) : P.tk('common.none', '');
        drawApps();
        drawKeys('svKeys', 'svKeysNote');
        show('svKeysChange', !P.draftKeys);
    }

    function fold(id, open) {
        $(id + 'Btn').setAttribute('aria-expanded', String(open));
        show(id + 'Body', open);
    }

    function drawApps() {
        const state = P.appsLoaded ? (P.apps.length ? '' : P.t('no_apps', '')) : P.appsFailed ? P.t('apps_failed', '') : P.t('loading_apps', '');
        say('svAppsNote', state || ts('apps_note'));
        show('svAppsRetry', P.appsFailed);
        rebuild('svAppsList', P.appsLoaded ? P.apps : [], (box) => (P.appsLoaded ? P.apps : []).forEach((app) => {
            if (!app || !app.package) return;
            const row = make('label', '', 'rec-row sv-app'), toggle = make('span', '', 'toggle-switch'), input = make('input', '');
            input.type = 'checkbox';
            input.setAttribute('data-package', app.package);
            input.addEventListener('change', () => {
                if (input.checked) P.selectedPackages.add(app.package);
                else P.selectedPackages.delete(app.package);
                draw();
            });
            const name = make('span', '', 'rec-row-text');
            name.appendChild(make('bdi', app.label || app.package));
            toggle.appendChild(input);
            toggle.appendChild(make('span', '', 'toggle-slider'));
            row.appendChild(name);
            row.appendChild(toggle);
            box.appendChild(row);
        }));
        Array.prototype.forEach.call($('svAppsList').querySelectorAll('input'), (input) => {
            input.checked = P.selectedPackages.has(input.getAttribute('data-package'));
        });
    }

    function drawKeys(id, noteId) {
        rebuild(id, keysText(), (box) => P.renderKeys(box, P.exitKeys));
        $(noteId).textContent = ts(P.ownerPin === true ? 'keys_pin' : 'keys_time')
            + (P.ownerPin === false ? ' ' + P.t('hide_combo_no_pin', '') : '');
    }

    /** "Next track ×3, Previous track ×3" for a question, which is plain text. */
    function keysText() {
        const runs = [];
        P.exitKeys.forEach((code) => {
            const last = runs[runs.length - 1];
            if (last && last.code === code) last.n++;
            else runs.push({ code: code, n: 1 });
        });
        return runs.map((run) => P.keyName(run.code) + (run.n > 1 ? ' ×' + run.n : '')).join(', ');
    }

    /** What a start would send now, with the keys the question names; null (said) when it can't start. */
    async function plan() {
        if (!ready()) return null;
        const choices = () => JSON.stringify([leave, P.keepChoice(), dashcamKept()]);
        const was = choices(), st = await fresh(true);
        // The save of "Leave OverDrive on the screen" failed meanwhile (said): this is no longer the visit asked for.
        if (!st || choices() !== was) return null;
        if (st.active || st.restoring) {
            P.notify(ts('already_on'), 'info');
            return null;
        }
        const day = lastDay(st), hidden = !leave;
        if (!day || !ready()) return null;
        // Hiding pauses everything by itself: the owner's own picks are sent so that they stay saved.
        const features = hidden ? P.features.filter((f) => P.ownFeatures.has(f)) : toPause();
        return { day: dayText(day, st), keys: keysText(), request: { endDate: day, hiddenPackages: Array.from(P.selectedPackages),
            disabledFeatures: features, hidden: hidden, keep: P.keepChoice() } };
    }

    async function start() {
        const asked = await plan();
        if (!asked) return;
        const hidden = asked.request.hidden, features = asked.request.disabledFeatures, what = kind(asked.request);
        const lines = [ts(what === 'hide' ? 'back_at' : what === 'pause' ? 'resumes_at' : 'apps_back_at', { date: asked.day })];
        if (hidden && document.documentElement.getAttribute('data-android-embed') === '1') lines.unshift(ts('ask_closes'));
        if (hidden || features.indexOf('proximity') >= 0) lines.push(ts('ask_locks'));
        if (hidden) lines.push(ts('ask_sooner', { keys: asked.keys }));
        const yes = await BYD.utils.confirmDialog({ title: what === 'hide' ? P.t('hide_confirm_title', '') : ts(what === 'pause' ? 'ask_pause' : 'ask_hide_apps'), body: lines.join('\n\n'),
            confirmLabel: verb(what) });
        if (!yes) return $('svStart').focus();
        // The question can stay open for minutes: the yes is for what it said.
        const now = await plan();
        if (!now) return;
        if (!same(now, asked)) return changed();
        await send('/api/service-mode/start', asked.request, P.t('start_failed', ''));
        if (P.lastStatus && P.lastStatus.active) {
            P.byId('smHideOverDrive').checked = hidden;
            P.ownFeatures = new Set(features);
        }
        land('svStart');
    }

    const verb = (what) => (what === 'hide' ? P.t('hide_title', '') : ts(what === 'pause' ? 'pause' : 'hide_apps'));

    /** The tapped button left with its card: focus goes to the new one. */
    async function land(tapped) {
        if (!$('svVisit').hidden) {
            if (tapped === 'svStart' || $('svEnd').hidden) $('svVisitTitle').focus();
        } else {
            await reading;
            if (!$('svMain').hidden) $('svStart').focus();
        }
    }

    /** What kind of visit it is: OverDrive hidden, paused, or only other apps hidden. */
    const kind = (st) => (st.hidden ? 'hide' : (st.disabledFeatures || []).length ? 'pause' : 'apps');
    const seen = (st) => [st.startedAtEpochMs, st.hidden, st.disabledFeatures, st.hiddenPackages];

    async function end() {
        const st = await fresh();
        if (!st || !st.active) return;
        const what = kind(st), lines = [];
        if (what !== 'apps') lines.push(ts(what === 'hide' ? 'ask_shows' : 'ask_restarts'));
        if ((st.hiddenPackages || []).length) lines.push(ts('ask_apps'));
        if ((st.disabledFeatures || []).indexOf('proximity') >= 0) lines.push(ts('ask_locks_again'));
        const yes = await BYD.utils.confirmDialog({ title: ts(what === 'hide' ? 'ask_back' : what === 'pause' ? 'ask_resume' : 'ask_show'),
            body: lines.join('\n\n'), confirmLabel: ts(what === 'hide' ? 'back_yes' : what === 'pause' ? 'resume' : 'show_apps') });
        if (!yes) return $('svEnd').focus();
        const now = await fresh();
        if (!now || !now.active) return;
        if (!same(seen(now), seen(st))) return changed();
        await send('/api/service-mode/end', { reason: 'phone' }, P.t('end_failed', ''));
        land('svEnd');
    }

    /** The reply is the visit as it now is. A refusal, or no answer, does not say that nothing happened: read it again. */
    async function send(path, body, failed) {
        P.setBusy(true);
        let reply = null;
        try {
            reply = await P.request(path, { method: 'POST', body: JSON.stringify(body) });
        } catch (error) {
            toast(error, failed);
        }
        try {
            if (reply) {
                P.renderStatus(reply);
                P.syncStatusTimer(reply);
            } else {
                await P.loadStatus();
            }
        } catch (_) {
            P.lastStatus = null;
            P.loadFailed = true;
        }
        P.setBusy(false);
    }

    // ---------------------------------------------------------------- during a visit

    function drawVisit(st) {
        const back = !!st.restoring, hidden = !!st.hidden, off = st.disabledFeatures || [], apps = st.hiddenPackages || [];
        const pending = hidden && !back && !st.entryHidden, what = kind(st), icon = back ? 'back' : what === 'pause' ? 'paused' : 'hidden';
        const home = st.home || {};
        $('svVisitIcon').className = 'sv-chip' + (back || pending ? ' is-off' : '');
        rebuild('svVisitIcon', icon, (box) => { box.innerHTML = ICONS[icon]; });
        say('svVisitTitle', ts(back ? 'coming_back' : pending ? 'hiding' : hidden ? 'is_hidden' : what === 'pause' ? 'is_paused' : 'apps_are_hidden'));
        const sub = back || pending ? [ts(back ? 'goes_on' : 'icon_left')]
            : [ts('until_date'), dayName(new Date(st.endsAtEpochMs), st.timeZoneId, st.serverLocalDate)];
        rebuild('svVisitSub', sub, (box) => {
            if (sub.length > 1) P.fill(box, sub[0], '{date}', sub[1]);
            else box.textContent = sub[0];
        });
        show('svEnd', !back);
        $('svEnd').disabled = P.busy;
        $('svEnd').textContent = ts(hidden ? 'bring_back' : what === 'pause' ? 'resume' : 'show_apps');

        const rows = [], row = (kind, text, detail) => rows.push([kind, text, detail || '']);
        if (st.lastError) row('wait', ts('not_done'), st.lastError);
        if (back && hidden) {
            row(st.entryHidden ? 'wait' : 'ok', ts(st.entryHidden ? 'icon_not_back' : 'icon_back'));
            // A car without OverDrive Launcher has nothing to wait for.
            if (home.state && home.state !== 'none') {
                row(home.state === 'kept' || home.state === 'deferred' || (home.stockHome === false && home.state !== 'restoring') ? 'ok' : 'wait',
                    P.t('hide_status_home', ''), P.homeLabel(home, true));
            }
        } else if (!back) {
            const kept = off.indexOf('dashcam') < 0;
            // The home screen still OverDrive's: the garage sees it.
            if (hidden && (home.stockHome === false || home.state === 'kept' || home.state === 'handing')) {
                row('wait', P.t('hide_status_home', ''), P.homeLabel(home, false));
            }
            if (what === 'pause') row('ok', count('features_paused', off.length));
            if (what !== 'apps') row(kept ? 'ok' : 'off', ts(kept ? 'dashcam_as_set' : 'dashcam_paused'));
            if (st.alertsKept) row('ok', ts('messages_on'), ts('messages_when'));
            if (hidden && (st.keep || {}).cabin_audio) row('ok', ts('sound_as_set'));
            if (apps.length) row('ok', count('apps_hidden', apps.length));
            row('shield', sentry(off));
        }
        rebuild('svRows', rows, (box) => rows.forEach((r) => {
            const line = make('div', '', 'sv-line is-' + r[0]), text = make('span', r[1]);
            line.innerHTML = ICONS[r[0]];
            if (r[2]) {
                const detail = make('small', '', 'ts-hint');
                detail.appendChild(make('bdi', r[2]));
                text.appendChild(detail);
            }
            line.appendChild(text);
            box.appendChild(line);
        }));

        // The ADB rescue, as classic says it. Details is hidden while restoring: on the card then.
        const rescue = $('svRescue'), at = $(back ? 'svVisit' : 'svDetailsBody');
        if (rescue.parentNode !== at) at.appendChild(rescue);
        show('svRescue', !!st.enabled && (hidden || apps.length > 0));
        const command = 'sh ' + (st.rescueScriptPath || '/data/local/tmp/overdrive-service-mode-rescue.sh');
        const rescueText = P.t(hidden ? 'manual_recovery_hidden' : 'manual_recovery', '');
        rebuild('svRescue', [rescueText, command], (box) => P.fill(box, rescueText, '{command}', command, 'sm-path'));

        fold('svDetails', detailsOpen);
        // The keys are the preset's: not shown while it is not read.
        show('svVisitKeysBox', hidden && P.presetRead === true);
        if (hidden) drawKeys('svVisitKeys', 'svVisitKeysNote');
        const names = P.featureLabels(), facts = [];
        const labelOf = (pkg) => (P.apps.filter((app) => app && app.package === pkg)[0] || {}).label || pkg;
        if (hidden) {
            facts.push([P.t('hide_status_home', ''), P.homeLabel(st.home, false)]);
            facts.push([ts('display'), P.clusterLabel(st.cluster)]);
        } else if (off.length) {
            facts.push([P.t('stat_features', ''), off.map((f) => names[f] || f).join(', ')]);
        }
        if (apps.length) facts.push([P.t('stat_apps', ''), apps.map(labelOf).join(', ')]);
        rebuild('svFacts', facts, (box) => facts.forEach((fact) => {
            const line = make('div', '', 'sv-in'), value = make('small', '', 'ts-hint');
            value.appendChild(make('bdi', fact[1]));
            line.appendChild(make('b', fact[0]));
            line.appendChild(value);
            box.appendChild(line);
        }));
    }

    // ---------------------------------------------------------------- the page

    /** The one key editor serves both interfaces: it moves to the one on the screen. */
    function follow() {
        const editor = $('smComboEditor'), simple = on();
        if (simple === shown) return;
        shown = simple;
        if (simple) $('svEditor').appendChild(editor);
        else $('smStillVisible').parentNode.insertBefore(editor, $('smStillVisible'));
        // The other cards take over what was chosen here; what is changed there is the choice on the way back.
        const now = () => JSON.stringify([P.hidden(), Array.from(P.ownFeatures).sort()]);
        if (simple && leave !== null && form !== now()) {
            leave = !P.hidden();
            picked = null;
            appsOnly = false;
        }
        if (!simple) form = now();
        if (P.lastStatus) P.renderStatus(P.lastStatus);
        if (P.appsLoaded) P.renderApps();
        if (!simple) P.applyHideState();
        draw();
    }

    /** What the app-wide switch brings on this page. */
    function nameAdvancedTile() {
        const input = $('odAdvHere'), name = input && input.closest('label').querySelector('[data-i18n="ui_mode.show_advanced"]');
        if (!name || $('svAdvHint')) return;
        const text = make('span', ''), hint = make('small', ts('advanced_hint'), 'ts-hint');
        hint.id = 'svAdvHint';
        hint.setAttribute('data-i18n', 'service_mode.simple.advanced_hint');
        name.parentNode.insertBefore(text, name);
        text.appendChild(name);
        text.appendChild(hint);
    }

    function keepSwitch(id, classic, name) {
        $(id).addEventListener('change', () => {
            // A pause with a saved choice takes the dashcam from the picks; a hidden visit's switch leaves them alone.
            const pause = name === 'dashcam' && leave && picked;
            const set = (kept) => {
                if (pause) P.ownFeatures[kept ? 'delete' : 'add']('dashcam');
                P.byId(classic).checked = kept;
            };
            const kept = $(id).checked;
            set(kept);
            save(() => {
                const body = { keep: P.keepChoice() }, picks = P.preset.disabledFeatures || [];
                if (pause) {
                    body.disabledFeatures = picks.filter((f) => f !== 'dashcam').concat(P.ownFeatures.has('dashcam') ? ['dashcam'] : []);
                }
                return body;
            }, () => {
                set(P.preset.keep[name]);
                // The saved picks and the saved switch can differ.
                if (pause) P.ownFeatures[(P.preset.disabledFeatures || []).indexOf('dashcam') < 0 ? 'delete' : 'add']('dashcam');
            });
            draw();
        });
    }

    function init() {
        const tap = (id, action) => $(id).addEventListener('click', action);
        tap('svStart', start);
        tap('svEnd', end);
        tap('svRetry', () => P.load());
        ['svAppsFailBtn', 'svAppsRetry'].forEach((id) => tap(id, () => (appsGone() ? reread() : P.loadApps())));
        tap('svOptionsBtn', () => { optionsOpen = !optionsOpen; draw(); });
        tap('svAppsBtn', () => { appsOpen = !appsOpen; draw(); });
        tap('svDetailsBtn', () => { detailsOpen = !detailsOpen; draw(); });
        tap('svKeysChange', () => P.editCombo(true));
        keepSwitch('svDashcam', 'smKeepDashcam', 'dashcam');
        keepSwitch('svAlerts', 'smKeepAlerts', 'alerts');
        keepSwitch('svSound', 'smKeepCabinAudio', 'cabin_audio');
        $('svLeave').addEventListener('change', () => {
            const set = (stays, hidden, features) => {
                leave = stays;
                picked = null;
                P.ownFeatures = new Set(features);
                P.byId('smHideOverDrive').checked = hidden;
                P.applyHideState();
            };
            const stays = $('svLeave').checked;
            if (!stays) appsOnly = !!picked && !P.ownFeatures.size && P.preset.hiddenPackages.length > 0;
            // Nothing picked: what the switch says pauses is picked now, so a reload and /service on pause it too.
            set(stays, !stays, stays && !P.ownFeatures.size && !appsOnly
                ? P.features.filter((f) => f !== 'dashcam' || !P.byId('smKeepDashcam').checked) : Array.from(P.ownFeatures));
            if (leave && P.draftKeys) P.editCombo(false);
            // Saved as classic saves its switch, with what pauses; not saved: what a reload would show.
            save(() => (P.hidden() ? { hidden: true } : { hidden: false, disabledFeatures: Array.from(P.ownFeatures) }),
                () => set(!P.preset.hidden && ((P.preset.disabledFeatures || []).length > 0 || P.preset.hiddenPackages.length > 0),
                    P.preset.hidden, P.preset.disabledFeatures));
            draw();
        });
        Object.keys(DAYS).concat('pick').forEach((id) => $('svDay_' + id).addEventListener('change', () => {
            if (id === 'pick' && !$('svDate').value && P.lastStatus) $('svDate').value = plus(P.lastStatus.serverLocalDate, 1);
            draw();
        }));
        ['input', 'change'].forEach((name) => $('svDate').addEventListener(name, draw));
        follow();
        window.addEventListener('od:ui-mode', follow);
        nameAdvancedTile();
        // The car app has its texts before the menu script has made the switch.
        document.addEventListener('app-shell:ready', nameAdvancedTile);
        // A visit, or the saved choices, can change from Telegram or another device while the page is in the background.
        document.addEventListener('visibilitychange', () => {
            if (document.hidden || !on() || P.busy) return;
            if (!P.lastStatus || !P.preset) return P.load();
            P.loadStatus().catch(() => {});
            saves().then(() => P.request('/api/service-mode/preset')).then((data) => {
                if (!P.busy && !same(saved(data.preset), saved(P.preset))) return reread();
            }).catch(() => {});
        });
    }

    window.ServiceModeSimple = { on: on, draw: draw };
    document.addEventListener('DOMContentLoaded', init);
})();
