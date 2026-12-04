/** Shared OEM dashcam pipeline status and startup polling for both settings pages. */
window.BYD = window.BYD || {};

BYD.oemDashcamSettings = {
    renderStatus(page, mode, data, continuousHint, smartHint) {
        const status = document.getElementById('oemPipelineStatus');
        const hint = document.getElementById('oemPipelineStatusHint');
        const badge = document.getElementById('oemPipelineBadge');
        const off = mode === 'off';
        const running = !!(data && data.pipelineRunning);
        const recording = !!(data && data.recording);
        // Off masks stale errors; a write error can coexist with a running pipeline.
        const writeErr = !!(data && data.lastWriteError && !off);
        const errored = writeErr || !!(data && data.lastStartError && !running && !recording && !off);
        const statusKey = off ? 'oem_dashcam.status_idle'
            : recording ? 'oem_dashcam.status_recording'
            : running ? 'oem_dashcam.status_armed' : 'oem_dashcam.status_starting';
        const translate = (node, key) => {
            node.setAttribute('data-i18n', key);
            node.textContent = BYD.i18n.t(key);
        };
        if (badge) {
            const active = !off && (running || recording);
            badge.classList.toggle('errored', errored);
            badge.classList.toggle('active', active);
            badge.classList.toggle('inactive', !errored && !active);
            translate(badge, errored ? 'oem_dashcam.status_error' : statusKey);
            badge.style.opacity = '';
        }
        if (status) {
            if (errored) {
                const message = data.lastWriteError || data.lastStartError || '';
                // The panoramic refusal and disk aborts show catalog text. Any other start failure shows the
                // generic text followed by the daemon's own (English) reason, so it is not hidden.
                const knownStart = !writeErr && data.lastStartErrorCode === 'id_panoramic';
                const reasonKey = writeErr ? 'oem_dashcam.write_error_disk'
                    : knownStart ? 'oem_dashcam.start_error_id_panoramic' : 'oem_dashcam.start_error_internal';
                const detail = !writeErr && !knownStart && data.lastStartError ? ' (' + data.lastStartError + ')' : '';
                // Keep the composed text when the language changes.
                status.removeAttribute('data-i18n');
                status.textContent = BYD.i18n.t(writeErr
                    ? 'oem_dashcam.write_error_prefix' : 'oem_dashcam.start_error_prefix') + BYD.i18n.t(reasonKey) + detail;
                if (message !== page._lastShownOemError) {
                    page._lastShownOemError = message;
                    console.warn('[OEM dashcam] ' + (writeErr ? 'write' : 'start') + ' error: ' + message);
                    if (BYD.utils && BYD.utils.toast) BYD.utils.toast(status.textContent, 'error');
                }
            } else {
                page._lastShownOemError = null;
                translate(status, statusKey);
            }
        }
        if (hint) translate(hint, off ? 'oem_dashcam.status_hint_off'
            : mode === 'continuous' ? continuousHint : smartHint);
        page._oemEverHydrated = true;
    },

    loadFailed(page, token) {
        // Keep the last real status through transient failures and ignore stale loads.
        if (page._oemLoadToken !== token || page._oemEverHydrated) return;
        const badge = document.getElementById('oemPipelineBadge');
        if (badge) {
            badge.classList.remove('errored', 'active');
            badge.classList.add('inactive');
            badge.textContent = BYD.i18n.t('oem_dashcam.status_idle');
        }
    },

    finishLoad(page, token, selector, runIsIdUnset) {
        // Even a superseded load must release the busy state; only the winner reveals the badge.
        if (selector) {
            selector.removeAttribute('aria-busy');
            selector.removeAttribute('data-hydrating');
        }
        if (page._oemLoadToken !== token) return;
        const badge = document.getElementById('oemPipelineBadge');
        if (badge) {
            badge.style.opacity = '';
            if (!runIsIdUnset && page._oemIdUnset !== true) badge.style.display = '';
        }
    },

    poll(page) {
        const token = (page._oemPollToken || 0) + 1;
        page._oemPollToken = token;
        const delays = [500, 1000, 2000, 3000, 4000, 5000, 5000, 5000];
        let prevSerialized = null;
        const tick = async (i) => {
            if (page._oemPollToken !== token) return;
            if (i >= delays.length) {
                try { await page.loadOemDashcam(); } catch (_) {}
                if (BYD.utils && BYD.utils.toast) BYD.utils.toast(BYD.i18n.t('oem_dashcam.start_timeout'), 'warn');
                return;
            }
            await new Promise(resolve => setTimeout(resolve, delays[i]));
            if (page._oemPollToken !== token) return;
            try {
                const response = await fetch('/api/oem-dashcam/config');
                const data = await response.json();
                // A newer poll may have started during the request.
                if (page._oemPollToken !== token) return;
                if (!data || !data.success) {
                    if (data && data.starting === false) {
                        await page.loadOemDashcam();
                        return;
                    }
                    return tick(i + 1);
                }
                if (data.pipelineRunning || data.lastStartError) {
                    await page.loadOemDashcam();
                    return;
                }
                // Refresh only when the startup snapshot changes.
                const serialized = JSON.stringify(data);
                if (serialized !== prevSerialized) {
                    prevSerialized = serialized;
                    try { await page.loadOemDashcam(); } catch (_) {}
                    if (page._oemPollToken !== token) return;
                }
                return tick(i + 1);
            } catch (e) {
                return tick(i + 1);
            }
        };
        tick(0);
    }
};
