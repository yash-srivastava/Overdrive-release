/**
 * New interface of the BYD Cloud page (#1944): which account, then the sign-in, then one card that says how it is.
 * BydCloud (surveillance.js) reads the status and keeps its cards for classic, where nothing here runs. Cards are
 * hidden by a class: app-tabs.js removes `hidden`. Chrome 58: no optional chaining, no flex gap, no AbortController.
 */
(function () {
    'use strict';
    const C = window.BydCloud;
    const svg = (paths) => '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' + paths + '</svg>';
    const ICONS = {
        cloud: svg('<path d="M18 10h-1.3A8 8 0 1 0 9 20h9a5 5 0 0 0 0-10z"/>'),
        ok: svg('<path d="M20 6 9 17l-5-5"/>'),
        warn: svg('<path d="M12 9v4M12 17h.01M10.3 3.9 1.8 18a2 2 0 0 0 1.7 3h17a2 2 0 0 0 1.7-3L13.7 3.9a2 2 0 0 0-3.4 0z"/>'),
        wait: svg('<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/>')
    };
    const WAIT_MS = 60000;
    // How long the car may still be working on a sign-in that got no answer.
    const SETTLE_MS = 90000;
    // The server's reasons this page has its own words for; it shows the server's text for the others.
    const REASONS = ['signin', 'pin_rejected', 'no_car', 'no_answer'];

    // failed: the first read got no answer. step: '' (the account, or which one), 'how', 'form'. base: the account the
    // form changes ('' = none). named: the form opened on that account. need: what BYD refused, so its field can't stay
    // empty. sent: a sign-in without an answer; it outlives the form, only check() clears it.
    let failed = false, step = '', own = false, base = '', named = false, busy = '', need = {}, sent = null, localKey = null;
    let note = null, lights = null, reading = Promise.resolve();
    const drawn = {};

    const $ = (id) => document.getElementById(id);
    const mode = () => document.documentElement.getAttribute('data-od-ui');
    const ts = (key, vars) => BYD.i18n.t('byd_cloud.simple.' + key, vars) || '';
    const toast = (text, type) => BYD.core.toast(text, type || 'error');
    const show = (id, yes) => $(id).classList.toggle('ts-off', !yes);
    // Only on a change: a screen reader reads a live region again each time it is written.
    const text = (id, value) => { if ($(id).textContent !== String(value)) $(id).textContent = value; };
    const value = (id) => $(id).value.trim();
    const same = (a, b) => String(a || '').toLowerCase() === String(b || '').toLowerCase();
    const status = () => C.lastStatus || null;
    const account = () => (status() && status().configured ? status().username || '' : '');
    const unanswered = () => (sent ? { kind: 'wait', text: ts(sent.again ? 'err_again_time' : 'err_time') } : null);

    function make(tag, content, className) {
        const node = document.createElement(tag);
        if (className) node.className = className;
        node.textContent = content;
        return node;
    }

    // ---------------------------------------------------------------- the car

    const situation = () => (status() ? [account().toLowerCase(), !!status().verified, !!status().signedOutElsewhere].join() : '');

    /** One read at a time, so that an older answer never lands on a newer one. */
    function load() {
        let before;
        reading = reading.then(() => { before = situation(); return C.loadStatus(); }).then((read) => {
            failed = !read && !status();
            // What the card said of the account before no longer holds; the form's note is about what was typed.
            if (!sent && situation() !== before) {
                lights = null;
                if (step !== 'form') {
                    note = null;
                    need = {};
                }
            }
            return read;
        });
        return reading;
    }

    /** {unknown: true} when no answer came: the car may still be doing it. */
    async function post(path, body) {
        let timer = 0;
        const late = new Promise((resolve) => { timer = setTimeout(() => resolve(null), WAIT_MS); });
        const reply = fetch('/api/bydcloud/' + path, {
            method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body || {})
        }).then((response) => response.json()).catch(() => null);
        const data = await Promise.race([reply, late]);
        clearTimeout(timer);
        return !data || ['timeout', 'daemon_unreachable', 'car_unreachable'].indexOf(data.code) >= 0 ? { unknown: true } : data;
    }

    /** Runs [work] with every control off; [name] is what the page says meanwhile. */
    async function during(name, work) {
        busy = name;
        draw();
        try {
            return await work();
        } finally {
            busy = '';
            draw();
        }
    }

    /** Whether the car still has the account [name] the tap was about; says so when not. */
    async function still(name) {
        if (!(await load())) {
            toast(ts('unreachable'));
            return false;
        }
        if (same(account(), name)) return true;
        close();
        toast(ts('changed'), 'info');
        return false;
    }

    /** What the reply said, in case the read that follows fails. */
    function adopt(next) {
        C.lastStatus = next;
        C.updateStatusUI(next, true);
        return load();
    }

    // ---------------------------------------------------------------- the sign-in

    const secret = () => ({ password: value('bcPassword'), pin: value('bcPin') });
    /** An empty password or PIN means the saved one, for the same account only. */
    const keeps = () => !!base && same(value('bcEmail'), base);

    function ready() {
        const typed = secret(), keep = keeps();
        return !!(value('bcEmail') && $('bcCountry').value
            && (typed.password || (keep && !need.password))
            && (typed.pin ? /^\d{4,6}$/.test(typed.pin) : keep && !need.pin));
    }

    function close() {
        step = '';
        note = unanswered();
        need = {};
        ['bcPassword', 'bcPin'].forEach((id) => { $(id).value = ''; });
        if ($('bcPassword').type !== 'password') C.togglePasswordVisibility('bcPassword', $('bcEye'));
    }

    function go(next) {
        note = unanswered();
        step = next;
        draw();
        window.scrollTo(0, 0);
        const title = $(next === 'how' ? 'bcHowTitle' : next === 'form' ? 'bcTitle' : account() || sent ? 'bcTitle' : 'bcChoiceTitle');
        title.focus();
    }

    /** [mine]: the account of the phone's BYD app. [name]: the saved account to change, shown in the form. */
    function openForm(mine, name) {
        const refused = need;
        close();
        need = refused;
        own = mine;
        base = account();
        named = !!name;
        $('bcEmail').value = name || '';
        $('bcCountry').value = name && status().countryCode ? status().countryCode : '';
        go('form');
    }

    /** The page's words for a refusal, or the server's [error] when it has none. */
    function refusal(reason, error) {
        let line = REASONS.indexOf(reason) >= 0 ? ts(reason === 'signin' && china() ? 'err_signin_phone' : 'err_' + reason) : error || ts('err_other');
        // in_progress: another sign-in is under way, so which account stays is not known yet.
        const going = reason === 'in_progress';
        if (step === 'form' && base && status().verified && !going) line += ' ' + ts('kept');
        return { kind: going || reason === 'no_answer' ? 'wait' : 'warn', text: line };
    }

    function failure(data) {
        need = { password: data.reason === 'signin', pin: data.reason === 'pin_rejected' };
        if (need.password) $('bcPassword').value = '';
        if (need.pin) $('bcPin').value = '';
        return Object.assign(refusal(data.reason, data.error), { detail: need.password || need.pin ? data.error : '' });
    }

    function signedIn() {
        close();
        lights = null;
        toast(ts(base ? 'saved' : 'title_ok'), 'success');
        go('');
    }

    /** Checks these details with BYD; the car saves them only when they work. */
    async function signIn(body) {
        // A yes for one account must not replace another one, set up elsewhere since.
        if (!(await still(base))) return;
        const checked = status().verified, at = performance.now();
        const data = await post('setup', body);
        if (data.unknown) {
            sent = { at: at, name: body.username, unsure: checked && same(body.username, base) };
            note = unanswered();
        } else if (data.success) {
            await adopt({ configured: true, verified: true, username: body.username, vin: data.vin || '', countryCode: body.countryCode, region: body.region, cloudPush: { cloudDataMerge: !!(status().cloudPush || {}).cloudDataMerge } });
            signedIn();
        } else {
            sent = null;
            // Refused on the PIN or the car list, the car may have signed its own account in again.
            await load();
            note = failure(data);
        }
    }

    /** After no answer: only reads, a second sign-in could cross the first one. */
    async function check() {
        if (!(await load())) return toast(ts('unreachable'));
        const now = status(), late = performance.now() - sent.at >= SETTLE_MS;
        const done = now.verified && same(now.username, sent.name);
        if (!late && (sent.again ? now.signedOutElsewhere : !done || sent.unsure)) {
            toast(unanswered().text, 'info');
        } else if (sent.again) {
            sent = null;
            note = now.signedOutElsewhere ? { kind: 'warn', text: ts('err_again') } : null;
            if (done && !note) toast(ts('title_ok'), 'success');
        } else if (sent.unsure) {
            // The same account as before: nothing tells whether the new password or PIN was saved.
            sent = null;
            close();
            lights = { kind: 'warn', text: ts('unsure') };
            go('');
            // The lights row, which would say it, is not there on these cards.
            if (!now.configured) toast(ts('err_not_yet'), 'info');
            else if (now.signedOutElsewhere) note = { kind: 'warn', text: ts('err_not_yet') + ' ' + ts('kept') };
        } else if (done) {
            sent = null;
            signedIn();
        } else {
            sent = null;
            note = { kind: 'warn', text: ts('err_not_yet') + (now.verified ? ' ' + ts('kept') : '') };
            // With no account the choice screen comes back, which has no place for the note.
            if (step !== 'form' && !now.configured) toast(note.text, 'info');
        }
    }

    async function connect() {
        if (busy) return;
        if (sent) return during('check', check);
        if (!ready()) return;
        const typed = secret(), country = C.getCountryMeta($('bcCountry').value);
        const body = { username: value('bcEmail'), countryCode: country.code, region: country.region, language: country.language };
        if (typed.password) body.password = typed.password;
        if (typed.pin) body.controlPin = typed.pin;
        // Another device may have taken this account: saving signs it out, so read, then ask.
        if (!(await during('read', () => still(base)))) return;
        if (keeps() && status().signedOutElsewhere && !(await ask('again'))) return;
        note = null;
        await during('connect', () => signIn(body));
        // The tapped button is off now: a refusal is read from the top of the card.
        if (step === 'form') $('bcTitle').focus();
    }

    // ---------------------------------------------------------------- the account

    const ask = (key, danger) => BYD.utils.confirmDialog({
        title: ts(key + '_title'), body: ts(key + '_body'), confirmLabel: ts(key + '_yes'), cancelLabel: BYD.i18n.t('common.cancel'), danger: !!danger
    });

    async function signInAgain() {
        const name = account();
        if (busy || !(await ask('again'))) return;
        note = null;
        await during('connect', async () => {
            if (!(await still(name)) || !status().signedOutElsewhere) return;
            const at = performance.now(), data = await post('signin-again');
            if (data.success) {
                await adopt(Object.assign({}, status(), { signedOutElsewhere: false }));
                toast(ts('title_ok'), 'success');
                return go('');
            }
            if (data.unknown) {
                sent = { at: at, name: name, again: true };
                note = unanswered();
            } else if (data.reason === 'signin') {
                // The saved password no longer works: the form asks for the new one.
                need = { password: true };
                $('bcCountry').value = status().countryCode;
                note = Object.assign(refusal('signin'), { detail: data.error });
            } else {
                note = { kind: 'warn', text: data.reason === 'no_answer' ? ts('err_again') : data.error || ts('err_other') };
            }
            await load();
        });
    }

    /** An older version saved details that never worked: tries them once more. */
    function retrySaved() {
        if (busy) return;
        const st = status(), country = C.getCountryMeta(st.countryCode);
        close();
        base = account();
        $('bcCountry').value = country.code;
        during('connect', () => signIn({ username: base, countryCode: country.code, region: country.region, language: country.language }));
    }

    async function disconnect() {
        const name = account();
        if (busy || !(await ask(status().verified ? 'off' : 'forget', true))) return;
        await during('off', async () => {
            if (!(await still(name))) return;
            const data = await post('clear');
            lights = null;
            if (data.success) {
                await adopt({ configured: false, verified: false });
                close();
                go('');
                // The classic form was filled with this account.
                ['bydEmail', 'bydPassword', 'bydPin'].forEach((id) => { $(id).value = ''; });
                toast(ts('off_done'), 'success');
            } else {
                await load();
                if (account()) toast(data.error || ts('unreachable'));
            }
        });
    }

    async function flash() {
        if (busy) return;
        lights = null;
        await during('lights', async () => {
            const data = await post('test', { action: 'flash_lights' });
            lights = data.success ? { kind: 'ok', text: ts('lights_ok') } : { kind: 'warn', text: ts('lights_no'), detail: data.error };
            // The answer can also be that another device took the account.
            await load();
        });
    }

    async function merge() {
        const wanted = $('bcMerge').checked;
        await during('merge', async () => {
            const data = await post('settings', { cloudDataMerge: wanted });
            if (data.success) status().cloudPush = Object.assign({}, status().cloudPush, { cloudDataMerge: wanted });
            else toast(data.error || ts('unreachable'));
            await load();
        });
    }

    // ---------------------------------------------------------------- drawing

    const china = () => $('bcCountry').value === 'CN';

    function drawNote(id, what) {
        show(id, !!what);
        // Simple says what to do; Advanced adds the server's own words, with BYD's code.
        const detail = what && what.detail && mode() === 'advanced' ? what.detail : '';
        const next = what ? [what.kind, what.text, detail].join('\n') : '';
        if (drawn[id] === next) return;
        drawn[id] = next;
        const box = $(id);
        box.textContent = '';
        if (!what) return;
        box.className = 'bc-note is-' + what.kind;
        box.innerHTML = ICONS[what.kind];
        const line = make('span', what.text);
        if (detail) line.appendChild(make('small', detail, 'ts-hint'));
        box.appendChild(line);
    }

    function drawForm() {
        const keep = keeps(), phone = china(), waiting = busy === 'connect';
        text('bcEmailLabel', ts(phone ? 'phone' : 'email'));
        $('bcEmail').type = phone ? 'tel' : 'email';
        text('bcEmailHint', named ? '' : ts((own ? 'own_hint' : 'second_hint') + (phone && !own ? '_phone' : '')));
        text('bcPasswordHint', keep && !need.password ? ts('keep') : '');
        text('bcPinHint', ts(keep && !need.pin ? 'keep' : 'pin_hint'));
        // Saving the same account signs out the device that took it.
        const warning = keep ? (status().signedOutElsewhere ? 'phone_out' : status().verified ? '' : 'phone_out_if') : own ? 'phone_out' : base ? 'phone_out_if' : 'phone_out_own';
        text('bcPhone', warning && ts(warning));
        ['bcCountry', 'bcEmail', 'bcPassword', 'bcPin', 'bcEye'].forEach((id) => { $(id).disabled = !!busy || !!sent; });
        $('bcForm').classList.toggle('is-busy', waiting || !!sent);
        text('bcGo', waiting ? ts('connecting') : sent ? ts('check') : note ? ts('try_again') : base ? BYD.i18n.t('common.save') : ts('connect'));
        $('bcGo').disabled = !!busy || !(sent || ready());
    }

    function drawDetails(st, verified) {
        show('bcDetails', st.configured === true);
        show('bcMergeRow', verified);
        show('bcVinRow', verified);
        show('bcNewsRow', verified);
        if (!st.configured) return;
        const region = C.regionLabels[C.normalizeRegion(st.region)];
        text('bcServer', BYD.i18n.t(region.i18n).replace(/\s*[(（][^)）]*[)）]\s*$/, ''));
        if (!verified) return;
        const push = st.cloudPush || {}, age = push.lastMessageAge;
        if (busy !== 'merge') $('bcMerge').checked = push.cloudDataMerge === true;
        $('bcMerge').disabled = !!busy || !!sent || typeof push.cloudDataMerge !== 'boolean';
        text('bcVin', st.vin || '—');
        text('bcAge', !(age >= 0) ? ts('news_none') : age < 60 ? BYD.i18n.t('surveillance.byd_age_seconds', { n: age })
            : BYD.i18n.t('surveillance.byd_age_minutes', { n: Math.floor(age / 60) }));
        const news = [];
        if (age >= 0 && (push.lockState === 'locked' || push.lockState === 'unlocked')) news.push(BYD.i18n.t('vehicle.' + push.lockState));
        if (age >= 0 && push.socPercent != null) news.push(ts('battery', { n: push.socPercent }));
        const box = $('bcNews');
        box.textContent = '';
        news.forEach((item, i) => {
            if (i) box.appendChild(document.createTextNode(' · '));
            box.appendChild(make('bdi', item));
        });
    }

    function draw() {
        if (!mode()) return;
        const st = status(), read = !!st, set = read && st.configured === true, verified = set && st.verified === true;
        const out = verified && st.signedOutElsewhere === true, form = read && step === 'form', how = read && step === 'how';
        const card = (set || !!sent) && !form && !how;
        show('bcWait', !read && !failed);
        show('bcFail', !read && failed);
        show('bcChoice', read && !set && !sent && !form && !how);
        show('bcGains', read && !set && !sent && !form && !how);
        show('bcHow', how);
        show('bcMain', form || card);
        show('bcForm', form);
        show('bcFoot', form);
        show('bcAct', card && (!!sent || out || !verified));
        show('bcSecond', card && out && !sent);
        show('bcRows', card && set);
        show('bcLights', card && verified && !out);
        show('bcRetry', card && !verified && !sent);
        show('bcChange', card && verified);
        if (!read) return;
        if (localKey === null && !set) readLocalKey();
        text('bcGain4', ts(localKey === false ? 'gain_keys' : 'gain_backup'));

        // Without an account the card only waits for a first sign-in's answer.
        const state = form || !set ? 'form' : out ? 'out' : verified ? 'ok' : 'saved';
        $('bcIcon').className = 'bc-chip is-' + state;
        $('bcIcon').innerHTML = ICONS[{ form: 'cloud', ok: 'ok' }[state] || 'warn'];
        text('bcTitle', state === 'form' ? ts(form && base ? 'title_change' : 'title_form') : ts('title_' + state));
        text('bcSub', form ? ts(base ? (verified ? 'sub_change' : 'sub_fix') : own ? 'sub_own' : 'sub_second') : state === 'out' || state === 'saved' ? ts('sub_' + state) : '');
        text('bcAccount', card ? st.username || '' : '');
        text('bcAct', busy === 'connect' ? ts('connecting') : ts(sent ? 'check' : out && !need.password ? 'again_yes' : 'check_details'));
        text('bcOffText', ts(verified ? 'off_yes' : 'forget_yes'));
        text('bcFlash', ts(busy === 'lights' ? 'flashing' : 'flash'));
        drawNote('bcNote', form || card ? note : null);
        drawNote('bcLightsNote', card && verified && !out ? lights : null);
        Array.from($('bcSimple').querySelectorAll('button')).forEach((button) => { button.disabled = !!busy; });
        // Until a sign-in without an answer is settled, "Check again" is the only action.
        ['bcRetry', 'bcChange', 'bcFlash', 'bcOff'].forEach((id) => { $(id).disabled = !!busy || !!sent; });
        drawForm();
        drawDetails(st, verified);
    }

    /** Without the car's own key (DiLink 5), locking from Vehicle Control needs the account. */
    function readLocalKey() {
        localKey = undefined;
        fetch('/api/vehicle/cloud-status').then((response) => response.json()).then((data) => {
            localKey = data.localRemoteKey;
            draw();
        }).catch(() => {});
    }

    function fillCountries() {
        C.ensureCountryOptions();
        const select = $('bcCountry'), chosen = select.value;
        select.innerHTML = $('bydCountryCode').innerHTML;
        const first = make('option', ts('choose_country'));
        first.value = '';
        first.disabled = true;
        select.insertBefore(first, select.firstChild);
        select.value = chosen;
    }

    /** What the app-wide switch brings on this page. */
    function nameAdvancedTile() {
        const input = $('odAdvHere'), name = input && input.closest('label').querySelector('[data-i18n="ui_mode.show_advanced"]');
        if (!name || $('bcAdvHint')) return;
        const box = make('span', ''), hint = make('small', ts('advanced_hint'), 'ts-hint');
        hint.id = 'bcAdvHint';
        hint.setAttribute('data-i18n', 'byd_cloud.simple.advanced_hint');
        name.parentNode.insertBefore(box, name);
        box.appendChild(name);
        box.appendChild(hint);
    }

    function init() {
        const tap = (id, action) => $(id).addEventListener('click', action);
        const back = () => {
            close();
            go('');
            if (sent) load().then(draw);
        };
        tap('bcReload', () => { failed = false; draw(); load().then(draw); });
        tap('bcPickSecond', () => { own = false; go('how'); });
        tap('bcPickOwn', () => openForm(true));
        tap('bcHowBack', back);
        tap('bcHowDone', () => openForm(false));
        tap('bcBack', back);
        tap('bcGo', connect);
        tap('bcEye', () => C.togglePasswordVisibility('bcPassword', $('bcEye')));
        tap('bcAct', () => (sent ? connect() : status().verified && !need.password ? signInAgain() : openForm(false, account())));
        tap('bcSecondRow', () => { need = {}; go('how'); });
        tap('bcFlash', flash);
        tap('bcChange', () => openForm(false, account()));
        tap('bcRetry', retrySaved);
        tap('bcOff', disconnect);
        $('bcMerge').addEventListener('change', merge);
        ['bcCountry', 'bcEmail', 'bcPassword', 'bcPin'].forEach((id) => ['input', 'change'].forEach((name) => $(id).addEventListener(name, draw)));
        fillCountries();
        BYD.i18n.onChange(() => {
            // These keep the words of the old language.
            note = unanswered() || (need.password ? refusal('signin') : need.pin ? refusal('pin_rejected') : null);
            lights = null;
            fillCountries();
            draw();
        });
        nameAdvancedTile();
        // The car app has its texts before the menu script has made the switch.
        document.addEventListener('app-shell:ready', nameAdvancedTile);
        window.addEventListener('od:ui-mode', () => {
            // Classic can change the account: what was said was about the one before.
            if (!mode()) {
                lights = null;
                need = {};
                note = unanswered();
            }
            draw();
        });
        // The phone can take the account while the page is in the background.
        document.addEventListener('visibilitychange', () => {
            if (!document.hidden && mode() && !busy && !sent) load().then(draw);
        });
    }

    /** The page's first read has ended; [read] is false when the car did not answer. */
    window.BydCloudSimple = {
        start: function (read) {
            init();
            failed = !read;
            draw();
        }
    };
})();
