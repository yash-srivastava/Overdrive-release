/*
 * Shortcut tokens (#1483) on the Sessions page: GET/POST /api/auth/shortcut-tokens,
 * POST .../revoke {id}. A token is shown once, right after it is created. ES5 only.
 */
(function () {
    'use strict';
    var BYD = window.BYD = window.BYD || {};

    function t(key, fallback, vars) {
        var v = null;
        try { v = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key, vars) : null; } catch (e) { v = null; }
        if (!v || v === key) v = fallback;
        if (vars) Object.keys(vars).forEach(function (n) { v = v.split('{' + n + '}').join(vars[n]); });
        return v;
    }

    function el(tag, cls, text) {
        var e = document.createElement(tag);
        if (cls) e.className = cls;
        if (text !== undefined) e.textContent = text;
        return e;
    }

    function when(sec) {
        if (!sec) return t('shortcuts.never', 'never');
        try {
            var opts = { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' };
            return new Date(sec * 1000).toLocaleString(BYD.i18n.getLang(), BYD.clock ? BYD.clock.options(opts) : opts);
        } catch (e) {
            return new Date(sec * 1000).toLocaleString();
        }
    }

    function call(path, method, payload) {
        var options = { method: method, cache: 'no-store', headers: {} };
        if (payload) {
            options.headers['Content-Type'] = 'application/json';
            options.body = JSON.stringify(payload);
        }
        return BYDAuth.fetch(path, options).then(function (r) {
            return r.json().then(function (data) {
                if (!r.ok || !data || data.success !== true) {
                    var err = new Error((data && data.error) || ('HTTP ' + r.status));
                    throw err;
                }
                return data;
            });
        });
    }

    function toast(message, kind) {
        if (BYD.utils && BYD.utils.toast) BYD.utils.toast(message, kind);
    }

    function copy(text) {
        if (navigator.clipboard && navigator.clipboard.writeText) {
            return navigator.clipboard.writeText(text);
        }
        return Promise.reject(new Error('clipboard unavailable'));
    }

    function renderList(tokens) {
        var list = document.getElementById('shortcutList');
        list.textContent = '';
        document.getElementById('shortcutEmpty').style.display = tokens.length ? 'none' : '';
        tokens.forEach(function (tok) {
            var row = el('div', 'setting-row');
            var info = el('div', 'setting-info');
            // Older tokens saved the English default name; show it in the app language too.
            var name = tok.label && tok.label !== 'iPhone Shortcut' ? tok.label : t('shortcuts.default_label', 'iPhone Shortcut');
            info.appendChild(el('div', 'setting-name', name));
            info.appendChild(el('div', 'setting-desc',
                t('shortcuts.last_used', 'Last used {date}', { date: when(tok.lastUsedAt) }) + ' · '
                + t('shortcuts.expires', 'Expires {date}', { date: when(tok.expiresAt) })));
            row.appendChild(info);
            var control = el('div', 'setting-control');
            var button = el('button', 'btn btn-danger-ghost', t('shortcuts.revoke', 'Revoke'));
            button.type = 'button';
            button.addEventListener('click', function () { revoke(tok, button); });
            control.appendChild(button);
            row.appendChild(control);
            list.appendChild(row);
        });
    }

    function showCreated(data) {
        var box = document.getElementById('shortcutCreated');
        var recipe = data.recipe || {};
        var url = window.location.origin + (recipe.path || '/api/vehicle/climate-preset');
        document.getElementById('shortcutToken').value = data.token || '';
        document.getElementById('shortcutUrl').textContent = url;
        document.getElementById('shortcutHeader').textContent =
            (recipe.header || 'Authorization') + ': ' + (recipe.headerValue || '');
        document.getElementById('shortcutBody').textContent = JSON.stringify(recipe.body || {}, null, 2);
        box.hidden = false;
    }

    function refresh() {
        return call('/api/auth/shortcut-tokens', 'GET').then(function (data) {
            document.getElementById('shortcutLoadError').style.display = 'none';
            renderList(data.tokens || []);
        }).catch(function () {
            document.getElementById('shortcutLoadError').style.display = '';
        });
    }

    function create() {
        var button = document.getElementById('shortcutCreateBtn');
        var label = document.getElementById('shortcutLabel').value || '';
        button.disabled = true;
        return call('/api/auth/shortcut-tokens', 'POST', { label: label }).then(function (data) {
            document.getElementById('shortcutLabel').value = '';
            showCreated(data);
            renderList(data.tokens || []);
        }).catch(function (e) {
            toast(e && e.message ? e.message : t('shortcuts.create_failed', "Couldn't create the token."), 'error');
        }).then(function () { button.disabled = false; });
    }

    function revoke(tok, button) {
        button.disabled = true;
        return call('/api/auth/shortcut-tokens/revoke', 'POST', { id: tok.id }).then(function (data) {
            toast(t('shortcuts.revoked', 'Token revoked'), 'success');
            renderList(data.tokens || []);
        }).catch(function () {
            button.disabled = false;
            toast(t('shortcuts.revoke_failed', "Couldn't revoke the token."), 'error');
        });
    }

    function hideCreated() {
        document.getElementById('shortcutToken').value = '';
        document.getElementById('shortcutHeader').textContent = '';
        document.getElementById('shortcutCreated').hidden = true;
    }

    function copyToken() {
        copy(document.getElementById('shortcutToken').value).then(function () {
            toast(t('shortcuts.copied', 'Copied'), 'success');
        }).catch(function () {
            document.getElementById('shortcutToken').select();
        });
    }

    BYD.shortcutTokens = { refresh: refresh, create: create, hideCreated: hideCreated, copyToken: copyToken };
})();
