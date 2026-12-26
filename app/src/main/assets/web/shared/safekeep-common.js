// ES5-only — shared SafeKeep text and size formatting.
window.SafeKeepCommon = (function () {
    'use strict';

    function t(key, fallback, vars) {
        var s = null;
        try { s = (window.BYD && BYD.i18n) ? BYD.i18n.t(key, vars) : null; } catch (e) { s = null; }
        if (!s || s === key) {
            s = fallback == null ? key : fallback;
            if (vars) {
                for (var k in vars) {
                    if (vars.hasOwnProperty(k)) s = s.split('{' + k + '}').join(String(vars[k]));
                }
            }
        }
        return s;
    }

    function fmtBytes(n) {
        n = Number(n) || 0;
        if (n < 1024) return BYD.units.size(n, 'B', 0);
        var u = ['KB', 'MB', 'GB', 'TB'];
        var i = -1;
        do { n = n / 1024; i++; } while (n >= 1024 && i < u.length - 1);
        return BYD.units.size(n, u[i], n >= 100 ? 0 : n >= 10 ? 1 : 2);
    }

    function reasonText(code) {
        if (!code) return '';
        var m = {
            offline: t('safekeep.r_offline', 'No internet connection'),
            waiting_wifi: t('safekeep.r_waiting_wifi', 'Waiting for Wi-Fi'),
            waiting_home_wifi: t('safekeep.r_waiting_home_wifi', 'Waiting for home Wi-Fi'),
            hotspot_is_mobile: t('safekeep.r_hotspot', 'Connected to a phone hotspot (counts as mobile data)'),
            waiting_mobile: t('safekeep.r_waiting_mobile', 'Wi-Fi uploads are turned off for this item'),
            waiting_parked: t('safekeep.r_waiting_parked', 'Waiting until the car is parked'),
            waiting_driving: t('safekeep.r_waiting_driving', 'Waiting until the car is driving'),
            waiting_charging: t('safekeep.r_waiting_charging', 'Waiting for charging'),
            outside_window: t('safekeep.r_outside_window', 'Outside the upload time window'),
            manual_only: t('safekeep.r_manual_only', 'Uploads only when you ask'),
            conditions_not_met: t('safekeep.r_conditions', 'Waiting for your custom conditions'),
            conditions_invalid: t('safekeep.r_conditions_invalid', 'Custom conditions are invalid'),
            clock_not_set: t('safekeep.r_clock', 'Waiting for the car clock to be set'),
            on_only_mode: t('safekeep.r_on_only', 'Car is off ("Vehicle on only" mode)'),
            low_12v: t('safekeep.r_low_12v', 'Paused to protect the 12 V battery'),
            parked_time_cap: t('safekeep.r_parked_cap', 'Parked upload time used up for this stop'),
            too_hot: t('safekeep.r_too_hot', 'Paused: head unit is hot'),
            recorder_busy: t('safekeep.r_recorder_busy', 'Paused: the recorder needs the card'),
            event_recording: t('safekeep.r_event', 'Paused while an event is recording'),
            live_view: t('safekeep.r_live_view', 'Paused while live view is open'),
            interactive: t('safekeep.r_interactive', 'Paused for blind spot / voice / remote view'),
            mobile_cap: t('safekeep.r_mobile_cap', 'Monthly mobile data allowance used'),
            mobile_repair: t('safekeep.r_mobile_repair', 'Mobile data waits for Wi-Fi: the upload record was repaired'),
            waiting_lan: t('safekeep.r_waiting_lan', 'Waiting for local network (Wi-Fi or VPN)'),
            paused_by_user: t('safekeep.r_paused', 'Paused by you'),
            backoff: t('safekeep.r_backoff', 'Retrying shortly'),
            rate_limited: t('safekeep.r_rate_limited', 'Storage asked us to slow down; retrying'),
            dest_needs_auth: t('safekeep.r_needs_auth', 'Sign-in expired — reconnect the storage'),
            needs_auth: t('safekeep.r_needs_auth', 'Sign-in expired — reconnect the storage'),
            dest_auth_retry: t('safekeep.r_auth_retry', 'SFTP login rejected — will retry automatically'),
            auth_retry: t('safekeep.r_auth_retry', 'SFTP login rejected — will retry automatically'),
            dest_quota_full: t('safekeep.r_quota_full', 'Storage is full'),
            quota_full: t('safekeep.r_quota_full', 'Storage is full'),
            LOCAL_IO: t('safekeep.r_local_io', 'Waiting for the SD card / file'),
            paused: t('safekeep.r_paused_generic', 'Paused'),
            yield: t('safekeep.r_yield', 'Waiting behind a higher-priority upload'),
            stopping: t('safekeep.r_paused_generic', 'Paused'),
            disabled: t('safekeep.disabled', 'Disabled'),
            dest_unavailable: t('safekeep.r_dest_unavailable', 'Storage settings need attention'),
            NETWORK: t('safekeep.r_network', 'Connection problem; retrying'),
            connection_refused: t('safekeep.r_connection_refused', 'Storage connection refused; check the server address, port and firewall. Retrying automatically.'),
            SESSION_GONE: t('safekeep.r_restarting', 'Restarting the upload'),
            CLOCK_SKEW: t('safekeep.r_clock', 'Waiting for the car clock to be set'),
            PERMANENT: t('safekeep.r_refused', 'The storage refused the upload'),
            CONFLICT: t('safekeep.r_conflict', 'The file changed on the storage; retrying'),
            unrouted: t('safekeep.r_skipped_unrouted', 'No longer in your SafeKeep rules'),
            empty: t('safekeep.r_skipped_empty', 'The file was empty'),
            user: t('safekeep.r_skipped_user', 'Skipped by you')
        };
        return Object.prototype.hasOwnProperty.call(m, code) ? m[code] : String(code).replace(/_/g, ' ');
    }

    // The daemon computes the relative delay, so the browser's clock and timezone do not matter.
    function retryText(dest) {
        var seconds = dest && dest.retryInSeconds;
        if (typeof seconds !== 'number' || !isFinite(seconds) || seconds <= 0) return '';
        return seconds < 90
            ? t('safekeep.retry_in_seconds', 'Next try in {n} s', { n: BYD.units.num(Math.ceil(seconds), 0) })
            : t('safekeep.retry_in_minutes', 'Next try in {n} min', { n: BYD.units.num(Math.ceil(seconds / 60), 0) });
    }

    function statusReason(status, code, dest) {
        var text = reasonText(code);
        if (!dest && code) {
            (status.destinations || []).forEach(function (d) {
                if (d && d.waitReason === code && d.retryInSeconds > 0
                        && (!dest || d.retryInSeconds < dest.retryInSeconds)) dest = d;
            });
        }
        var retry = retryText(dest);
        return text && retry ? text + ' · ' + retry : text;
    }

    return { t: t, fmtBytes: fmtBytes, reasonText: reasonText, retryText: retryText, statusReason: statusReason };
}());
