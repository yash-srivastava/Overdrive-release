/**
 * OverDrive - WireGuard setup page.
 * Shows the tunnel status and lets the user upload or paste the config their
 * router exported. The private key is write-only: the API never returns it.
 */

var WG = {
    MAX_BYTES: 16 * 1024,
    refreshInterval: null,
    saving: false,
    exposeSaving: false,
    exposeEnabled: null,
    refreshGeneration: 0,
    refreshPending: false,
    fileGeneration: 0,
    fileReading: false,

    init: function () {
        var self = this;
        this.refresh();
        this.refreshInterval = setInterval(function () { self.refresh(); }, 5000);
        var input = document.getElementById('wgConfig');
        if (input) input.addEventListener('input', function () {
            ++self.fileGeneration;
            self.fileReading = false;
            self.showError('');
        });
    },

    // i18n lookup with an English fallback while the catalog is still loading.
    T: function (key, fallback, vars) {
        var v = (window.BYD && BYD.i18n && BYD.i18n.t) ? BYD.i18n.t(key, vars) : null;
        if (v == null || v === key) {
            v = fallback;
            if (vars) {
                for (var name in vars) {
                    if (vars.hasOwnProperty(name)) v = v.split('{' + name + '}').join(vars[name]);
                }
            }
        }
        return v;
    },

    // ==================== STATUS ====================

    refresh: function () {
        var self = this;
        if (this.exposeSaving || this.refreshPending) return;
        this.refreshPending = true;
        var generation = ++this.refreshGeneration;
        return fetch('/api/wireguard')
            .then(function (resp) { return resp.ok ? resp.json() : null; })
            .then(function (data) {
                if (generation === self.refreshGeneration) self.render(data);
            })
            .catch(function () {
                if (generation === self.refreshGeneration) self.render(null);
            }).then(function () {
                if (generation === self.refreshGeneration) self.refreshPending = false;
            });
    },

    render: function (data) {
        var dot = document.getElementById('wgDot');
        var state = document.getElementById('wgState');
        var detail = document.getElementById('wgDetail');
        var delBtn = document.getElementById('wgDeleteBtn');
        this.renderExpose(data);
        if (!dot || !state || !detail) return;

        if (!data) {
            dot.className = 'conn-dot stopped';
            state.textContent = this.T('wireguard.status_unavailable', 'Status unavailable');
            detail.textContent = '';
            return;
        }

        var configured = !!data.configured;
        var running = !!data.running;
        var summary = data.summary || null;
        var status = running ? (data.status || null) : null;
        if (delBtn) delBtn.style.display = configured ? '' : 'none';

        var cls = 'stopped';
        var text;
        var lines = [];
        if (!configured) {
            text = this.T('wireguard.status_none', 'No configuration yet');
        } else if (!running) {
            text = this.T('wireguard.status_stopped', 'Configured, tunnel not running');
        } else if (!status) {
            cls = 'reconnecting';
            text = this.T('wireguard.status_starting', 'Starting...');
        } else {
            var peer = this.bestPeer(status);
            var endpoint = (peer && peer.endpoint) ||
                (summary && summary.endpoints && summary.endpoints[0]) || '';
            if (status.state === 'connected') {
                cls = 'connected';
                text = this.T('wireguard.status_connected', 'Connected to {endpoint}', { endpoint: endpoint });
                lines.push(this.handshakeText(peer));
            } else if (status.state === 'error') {
                cls = 'disconnected';
                text = this.T('wireguard.status_error', 'Error: {error}', { error: status.error || '?' });
            } else if (status.state === 'reloading') {
                cls = 'reconnecting';
                text = this.T('wireguard.status_reloading', 'Applying the new configuration...');
            } else if (status.state === 'stopped') {
                text = this.T('wireguard.status_stopped', 'Configured, tunnel not running');
            } else {
                cls = 'reconnecting';
                text = this.T('wireguard.status_connecting', 'Connecting to {endpoint}...', { endpoint: endpoint });
            }
        }

        var addresses = (status && status.addresses && status.addresses.length) ? status.addresses
            : (summary && summary.addresses) || [];
        var routes = (status && status.routes && status.routes.length) ? status.routes
            : (summary && summary.routes) || [];
        if (configured && addresses.length) {
            lines.push(this.T('wireguard.detail_address', 'Tunnel address: {value}', { value: addresses.join(', ') }));
        }
        if (configured && routes.length) {
            lines.push(this.T('wireguard.detail_routes', 'Routes: {value}', { value: routes.join(', ') }));
        }

        // The saved preference alone does not mean that a listener is live.
        var urls = this.dashboardUrls(data, status);
        if (urls.length) {
            lines.push(this.T('wireguard.detail_dashboard', 'Dashboard: {value}', { value: urls.join(', ') }));
        }

        dot.className = 'conn-dot ' + cls;
        state.textContent = text;
        // textContent with newlines + pre-line keeps user data out of innerHTML.
        detail.textContent = lines.join('\n');
    },

    dashboardUrls: function (data, status) {
        if (!data.configured || data.expose_dashboard !== true || !status ||
                !Array.isArray(status.expose) || !Array.isArray(status.addresses)) return [];
        var port = status.expose[0];
        if (!Number.isInteger(port) || port < 1 || port > 65535) return [];
        return status.addresses.filter(function (address) {
            return typeof address === 'string' && address.split('/')[0] !== '';
        }).map(function (address) {
            var ip = address.split('/')[0];
            var host = ip.indexOf(':') >= 0 ? '[' + ip + ']' : ip;
            return 'http://' + host + (port === 80 ? '' : ':' + port);
        });
    },

    renderExpose: function (data) {
        var input = document.getElementById('wgExpose');
        if (!input || this.exposeSaving) return;
        this.exposeEnabled = data && typeof data.expose_dashboard === 'boolean'
            ? data.expose_dashboard : null;
        input.checked = this.exposeEnabled === true;
        input.disabled = this.exposeEnabled === null;
    },

    setExpose: function (input) {
        var self = this;
        if (this.exposeSaving || this.exposeEnabled === null || input.disabled) return;
        var enabled = input.checked;
        if (enabled === this.exposeEnabled) return;
        this.exposeSaving = true;
        input.disabled = true;
        // Invalidate any status request started before the preference changed.
        ++this.refreshGeneration;
        this.refreshPending = false;
        return fetch('/api/wireguard/expose', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ enabled: enabled })
        }).then(function (resp) {
            return resp.json().catch(function () { return null; }).then(function (result) {
                if (!resp.ok || !result || !result.success || result.expose_dashboard !== enabled) {
                    throw new Error((result && result.error) || self.T('errors.save_failed', 'Save failed'));
                }
                self.exposeEnabled = enabled;
                self.toast(self.T('wireguard.expose_saved', 'Preference saved. Restart WireGuard on the car to apply it.'), 'success');
            });
        }).catch(function (error) {
            self.toast(error.message || self.T('errors.save_failed', 'Save failed'), 'error');
        }).then(function () {
            self.exposeSaving = false;
            input.checked = self.exposeEnabled === true;
            // Re-enable only after a fresh, authoritative read.
            return self.refresh();
        });
    },

    bestPeer: function (status) {
        var peers = status.peers || [];
        var best = null;
        for (var i = 0; i < peers.length; i++) {
            if (!best || (peers[i].last_handshake || 0) > (best.last_handshake || 0)) best = peers[i];
        }
        return best;
    },

    handshakeText: function (peer) {
        var at = peer ? (peer.last_handshake || 0) : 0;
        if (at <= 0) return this.T('wireguard.handshake_none', 'No handshake yet');
        var ago = Math.max(0, Math.floor(Date.now() / 1000) - at);
        if (ago < 120) return this.T('wireguard.handshake_seconds', 'Last handshake {n}s ago', { n: ago });
        if (ago < 7200) return this.T('wireguard.handshake_minutes', 'Last handshake {n}m ago', { n: Math.floor(ago / 60) });
        return this.T('wireguard.handshake_hours', 'Last handshake {n}h ago', { n: Math.floor(ago / 3600) });
    },

    // ==================== INPUT ====================

    onFile: function (input) {
        var self = this;
        var file = input.files && input.files[0];
        if (!file) return;
        var generation = ++this.fileGeneration;
        input.value = '';
        this.fileReading = false;
        if (file.size > this.MAX_BYTES) {
            this.showError(this.T('wireguard.file_too_large', 'That file is too large for a WireGuard config'));
            return;
        }
        this.fileReading = true;
        var reader = new FileReader();
        reader.onload = function () {
            if (generation !== self.fileGeneration) return;
            self.fileReading = false;
            document.getElementById('wgConfig').value = String(reader.result || '');
            self.showError('');
        };
        reader.onerror = function () {
            if (generation !== self.fileGeneration) return;
            self.fileReading = false;
            self.showError(self.T('wireguard.file_unreadable', 'Could not read that file'));
        };
        try {
            reader.readAsText(file);
        } catch (e) {
            reader.onerror();
        }
    },

    showError: function (message) {
        var el = document.getElementById('wgError');
        if (!el) return;
        el.textContent = message || '';
        el.style.display = message ? 'block' : 'none';
    },

    toast: function (message, type) {
        if (window.BYD && BYD.utils && BYD.utils.toast) BYD.utils.toast(message, type === 'error' ? 'error' : 'success');
    },

    // ==================== ACTIONS ====================

    setConfigBusy: function (busy) {
        this.saving = busy;
        var save = document.getElementById('wgSaveBtn');
        var remove = document.getElementById('wgDeleteBtn');
        if (save) save.disabled = busy;
        if (remove) remove.disabled = busy;
    },

    save: function () {
        var self = this;
        if (this.saving) return;
        if (this.fileReading) {
            this.showError(this.T('common.loading', 'Loading...'));
            return;
        }
        var text = document.getElementById('wgConfig').value;
        if (!text.trim()) {
            this.showError(this.T('wireguard.err_empty', 'Paste or upload a config first'));
            return;
        }
        this.setConfigBusy(true);
        var generation = this.fileGeneration;
        this.showError('');
        return fetch('/api/wireguard/config', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ config: text })
        })
            .then(function (resp) {
                return resp.json().then(function (result) {
                    return { ok: resp.ok, result: result };
                });
            })
            .then(function (reply) {
                var result = reply.result;
                self.setConfigBusy(false);
                if (reply.ok && result && result.success) {
                    // A save must not erase an edit or file selected while it was in flight.
                    if (generation === self.fileGeneration) {
                        document.getElementById('wgConfig').value = '';
                    }
                    self.toast(self.T('wireguard.toast_saved', 'WireGuard config saved'), 'success');
                    self.refresh();
                } else {
                    self.showError((result && result.error) || self.T('errors.save_failed', 'Save failed'));
                }
            })
            .catch(function (e) {
                self.setConfigBusy(false);
                self.showError(self.T('wireguard.network_error', 'Network error: {message}', { message: e.message }));
            });
    },

    remove: function () {
        var self = this;
        if (this.saving) return;
        if (!window.confirm(this.T('wireguard.confirm_delete',
                'Delete the WireGuard config? The private key is removed and the tunnel stops.'))) return;
        this.setConfigBusy(true);
        return fetch('/api/wireguard/config', { method: 'DELETE' })
            .then(function (resp) {
                return resp.json().then(function (result) {
                    return { ok: resp.ok, result: result };
                });
            })
            .then(function (reply) {
                var result = reply.result;
                if (reply.ok && result && result.success) {
                    self.toast(self.T('wireguard.toast_deleted', 'WireGuard config deleted'), 'success');
                    self.refresh();
                } else {
                    self.toast((result && result.error) || self.T('errors.delete_failed', 'Delete failed'), 'error');
                }
            })
            .catch(function (e) {
                self.toast(self.T('wireguard.network_error', 'Network error: {message}', { message: e.message }), 'error');
            }).then(function () { self.setConfigBusy(false); });
    }
};
