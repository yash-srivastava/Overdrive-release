(function () {
    'use strict';

    function init() {
        const section = document.getElementById('screenshotPrivacySection');
        const toggle = document.getElementById('screenshotPrivacyToggle');
        const status = document.getElementById('screenshotPrivacyStatus');
        if (!section || !toggle || !status) return;
        let saved = null;
        let writable = false;
        let pending = false;

        function text(key, fallback) {
            const i18n = window.BYD && window.BYD.i18n;
            return (i18n && typeof i18n.t === 'function' && i18n.t(key)) || fallback;
        }

        async function request(method, enabled) {
            const options = { method, credentials: 'same-origin', cache: 'no-store' };
            if (method === 'POST') {
                options.headers = { 'Content-Type': 'application/json' };
                options.body = JSON.stringify({ enabled });
            }
            const response = await fetch('/api/settings/screenshot-privacy', options);
            if (!response.ok || response.headers.get('X-OverDrive-Offline') !== null) {
                throw new Error('Live preference unavailable');
            }
            const data = await response.json();
            if (data.success !== true || typeof data.enabled !== 'boolean') {
                throw new Error('Invalid preference');
            }
            return data;
        }

        function render(enabled) {
            saved = enabled;
            toggle.checked = enabled;
            const privacy = window.BYD && window.BYD.screenshotPrivacy;
            if (privacy && typeof privacy.setEnabled === 'function') privacy.setEnabled(enabled);
        }

        async function refresh() {
            if (pending || document.hidden) return;
            pending = true;
            toggle.disabled = true;
            try {
                const data = await request('GET');
                writable = data.writable === true;
                render(data.enabled);
                section.hidden = false;
                status.textContent = writable ? '' : text('about.screenshot_privacy_read_only',
                    'Screenshot privacy is read-only on this connection.');
            } catch (e) {
                writable = false;
                status.textContent = text('about.screenshot_privacy_load_failed',
                    'Could not load screenshot privacy mode.');
            } finally {
                pending = false;
                toggle.disabled = !writable || saved === null;
            }
        }

        toggle.addEventListener('change', async () => {
            const wanted = toggle.checked;
            if (pending || !writable || saved === null) {
                if (saved !== null) toggle.checked = saved;
                return;
            }
            pending = true;
            toggle.disabled = true;
            try {
                const data = await request('POST', wanted);
                if (data.enabled !== wanted) throw new Error('Unexpected saved preference');
                render(data.enabled);
                status.textContent = '';
            } catch (e) {
                toggle.checked = saved;
                writable = false;
                status.textContent = text('about.screenshot_privacy_save_failed',
                    'Could not save screenshot privacy mode.');
            } finally {
                pending = false;
                toggle.disabled = !writable;
            }
        });

        document.addEventListener('visibilitychange', refresh);
        refresh();
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
