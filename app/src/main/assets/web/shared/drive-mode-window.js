/* Remote control for the BYD100F native Drive Mode Window preference. */
(function () {
    var path = '/api/vehicle/drive-mode-window';
    var state = null;
    var loading = false;
    var loadFailed = false;
    var saving = false;

    function t(key, fallback) {
        var value = window.BYD && BYD.i18n && BYD.i18n.t
            ? BYD.i18n.t(key) : null;
        return value && value !== key ? value : fallback;
    }

    function statusText(data) {
        if (!data) return t('about.drive_mode_window_error', 'Could not reach the OverDrive service. Try again in a moment.');
        if (data.failed) return t('about.drive_mode_window_failed', 'Could not finish changing this setting. Switch it again to retry.');
        if (!data.enabled) return t('about.drive_mode_window_off', 'Off');
        if (data.lastResult === 'floating') {
            return t('about.drive_mode_window_floating', 'On: OverDrive is in a floating window');
        }
        if (data.lastResult === 'not_honoured'
                || data.lastResult === 'apply_failed'
                || data.lastResult === 'settings_unconfirmed'
                || data.freeformAvailable === false) {
            return t('about.drive_mode_window_restart', 'On, but the head unit did not accept the floating window. Restart the head unit once and try again.');
        }
        return t('about.drive_mode_window_waiting', 'On: OverDrive moves to a floating window the next time it is in front');
    }

    function render(message) {
        var section = document.getElementById('driveModeWindowSection');
        var toggle = document.getElementById('driveModeWindowToggle');
        var status = document.getElementById('driveModeWindowStatus');
        if (!section || !toggle || !status) return;
        if (state && state.platform === false) {
            section.hidden = true;
            return;
        }
        section.hidden = false;
        toggle.checked = !!(state && state.enabled);
        toggle.disabled = saving || loading || loadFailed || !state || state.platform !== true;
        status.textContent = message || (state && state.platform === true
            ? statusText(state)
            : t('about.drive_mode_window_error', 'Could not reach the OverDrive service. Try again in a moment.'));
    }

    async function request(method, body) {
        var options = {
            method: method,
            cache: 'no-store',
            credentials: 'same-origin'
        };
        if (body) {
            options.headers = { 'Content-Type': 'application/json' };
            options.body = JSON.stringify(body);
        }
        if (window.BYDAuth && typeof BYDAuth.fetch === 'function') {
            return BYDAuth.fetch(path, options);
        }
        return fetch(path, options);
    }

    async function load() {
        if (loading || saving || document.hidden || (state && state.platform === false)) return;
        loading = true;
        render(t('about.drive_mode_window_loading', 'Checking head-unit support…'));
        var message = null;
        try {
            var response = await request('GET');
            if (!response.ok) throw new Error('HTTP ' + response.status);
            var data = await response.json();
            if (!data || typeof data.platform !== 'boolean') throw new Error('Invalid status');
            state = data;
            loadFailed = false;
        } catch (error) {
            loadFailed = true;
            message = t('about.drive_mode_window_error', 'Could not reach the OverDrive service. Try again in a moment.');
        } finally {
            loading = false;
            render(message);
        }
    }

    async function save() {
        var toggle = document.getElementById('driveModeWindowToggle');
        if (!toggle || loading || saving || loadFailed || !state || state.platform !== true) return;
        var previous = !!state.enabled;
        var enabled = toggle.checked;
        var message = null;
        state.enabled = enabled;
        saving = true;
        render(t('about.drive_mode_window_saving', 'Saving…'));
        try {
            var response = await request('POST', { enabled: enabled });
            var data = await response.json();
            if (!response.ok || !data || data.platform !== true) {
                throw new Error(data && (data.error || data.message)
                    || t('about.drive_mode_window_failed', 'Could not finish changing this setting. Switch it again to retry.'));
            }
            state = data;
            loadFailed = false;
            render();
        } catch (error) {
            if (state) state.enabled = previous;
            message = error && error.message
                ? error.message
                : t('about.drive_mode_window_failed', 'Could not finish changing this setting. Switch it again to retry.');
        } finally {
            saving = false;
            render(message);
        }
    }

    document.addEventListener('DOMContentLoaded', function () {
        var toggle = document.getElementById('driveModeWindowToggle');
        if (toggle) toggle.addEventListener('change', save);
        load();
        if (window.BYD && BYD.i18n && BYD.i18n.onChange) {
            BYD.i18n.onChange(function () { render(); });
        }
        document.addEventListener('visibilitychange', function () {
            if (!document.hidden) load();
        });
        window.addEventListener('pageshow', load);
        window.setInterval(load, 15000);
    });
}());
