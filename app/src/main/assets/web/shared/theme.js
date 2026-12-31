/**
 * BYD Champ — Web-shell theme bootstrap
 *
 * SOTA pattern:
 *   1. **Instant first paint** — read localStorage synchronously and stamp
 *      <html data-theme="…"> BEFORE any other CSS evaluates. Eliminates the
 *      dark-flash that plagues "load JS, fetch, then apply" approaches.
 *   2. **Server-of-truth sync** — async-fetch /api/settings/appearance to
 *      pick up changes made on another device (or the Android shell). If the
 *      server value differs from localStorage, re-stamp + cache. Idempotent.
 *   3. **System mode** — when the user picks "auto", follow
 *      prefers-color-scheme and listen for changes so the app flips with the
 *      OS in real time. The picker remembers the auto choice; we don't store
 *      a derived dark/light value.
 *   4. **API surface** — BYD.theme.{get(), set(value), apply()} so the
 *      settings UI / dropdown picker works the same on every page.
 *
 * Default: dark. The Android WebViewFragment ALSO stamps data-theme on every
 * page-load — when running in-app, that wins (set later) and overrides this
 * file's stamp. Outside the app (Chrome / tunnel / standalone PWA), this
 * bootstrap is the only theme source.
 */
(function () {
    'use strict';
    var STORAGE_KEY = 'overdrive_theme';
    var DEFAULT_THEME = 'dark';
    var themeSelectedLocally = false;

    // Direction has to be on <html> before the stylesheet, same as the theme.
    // core.js only sets dir after the language file arrives, so every Hebrew
    // navigation first paints the English layout (sidebar on the left, content
    // pushed right) and then jumps. On a phone the sidebar's transform
    // transition also slides that menu across the screen.
    (function stampDir() {
        var lang = '';
        try {
            if (window.AndroidBridge && typeof window.AndroidBridge.getAppLocale === 'function') {
                lang = window.AndroidBridge.getAppLocale() || '';
            }
        } catch (e) {}
        if (!lang) {
            try { lang = localStorage.getItem('overdrive_locale') || ''; } catch (e) {}
        }
        if (!lang && navigator.language) lang = navigator.language;
        var base = String(lang).toLowerCase().split('-')[0];
        if (base === 'iw') base = 'he';
        document.documentElement.setAttribute('dir', (base === 'he' || base === 'ar') ? 'rtl' : 'ltr');
    })();

    // Translate [data-i18n] text while the HTML is still being parsed, so a
    // non-English page paints translated from the very first frame instead of
    // showing the English markup until core.js fetches the catalog. The
    // catalog comes from the app bundle via AndroidBridge, else the copy
    // core.js cached in localStorage on the last load, for the language
    // core.js resolved then (this file has no resolveLang()). A cold cache
    // paints as before: there is no synchronous fetch. core.js picks up
    // window.__odI18nEarly, does the full hydrate and refreshes browser caches.
    // English users skip all of this.
    (function earlyI18n() {
        var code = '';
        try {
            if (window.AndroidBridge && typeof window.AndroidBridge.getAppLocale === 'function') {
                code = window.AndroidBridge.getAppLocale() || '';
            }
        } catch (e) {}
        if (!code) {
            try { code = localStorage.getItem('overdrive_i18n_catalog_lang') || ''; } catch (e) {}
        }
        if (/^iw(-|$)/i.test(code)) code = 'he';
        if (/^he-/i.test(code)) code = 'he';
        if (!code || /^en(-|$)/i.test(code)) return;
        var fromBundle = false;
        function load(lang) {
            try {
                if (window.AndroidBridge && typeof window.AndroidBridge.getI18nCatalog === 'function') {
                    var b = window.AndroidBridge.getI18nCatalog(lang);
                    if (b) {
                        var parsed = JSON.parse(b);
                        if (parsed) {
                            fromBundle = true;
                            return parsed;
                        }
                    }
                }
            } catch (e) {}
            try {
                var c = localStorage.getItem('overdrive_i18n_catalog_' + lang);
                if (c) return JSON.parse(c);
            } catch (e) {}
            return null;
        }
        var cat = load(code);
        if (!cat) return;
        function look(key) {
            if (cat[key] != null) return cat[key];
            var cur = cat, parts = key.split('.');
            for (var i = 0; i < parts.length && cur != null; i++) cur = cur[parts[i]];
            return cur;
        }
        // Each element is translated once. A later text-node record under an element already
        // done is a page script writing it, and the script's text must win.
        function apply(el) {
            if (el.__odI18nEarly) return;
            var v = look(el.getAttribute('data-i18n'));
            if (typeof v !== 'string') return;
            for (var c = el.firstChild; c; c = c.nextSibling) {
                if (c.nodeType === 3 && /\S/.test(c.nodeValue)) {
                    if (c.nodeValue !== v) c.nodeValue = v;
                    el.__odI18nEarly = true;
                    return;
                }
            }
        }
        var obs = new MutationObserver(function (records) {
            for (var i = 0; i < records.length; i++) {
                var added = records[i].addedNodes;
                for (var j = 0; j < added.length; j++) {
                    var n = added[j];
                    if (n.nodeType === 3) {
                        if (n.parentNode && n.parentNode.hasAttribute && n.parentNode.hasAttribute('data-i18n')) apply(n.parentNode);
                    } else if (n.nodeType === 1) {
                        if (n.hasAttribute('data-i18n')) apply(n);
                        var inner = n.querySelectorAll('[data-i18n]');
                        for (var k = 0; k < inner.length; k++) apply(inner[k]);
                    }
                }
            }
        });
        var existing = document.querySelectorAll('[data-i18n]');
        for (var e = 0; e < existing.length; e++) apply(existing[e]);
        obs.observe(document.documentElement, { childList: true, subtree: true });
        window.__odI18nEarly = { lang: code, catalog: cat, fromBundle: fromBundle,
            stop: function () { obs.disconnect(); } };
    })();

    // ─── Step 0: viewport-height stabilizer ─────────────────────────────────
    // Android System WebView (and iOS Safari) resolve vh / dvh / svh / lvh
    // ONCE and don't reliably recompute them when the device rotates. After a
    // landscape→portrait flip the layout root keeps the OLD (taller-landscape)
    // height, so the bottom of the page is pushed past the visible viewport —
    // i.e. "the page is cut off". This was previously papered over with a
    // standalone-PWA @media svh/lvh dance in styles.css; the real fix is to
    // publish the live height as a CSS custom property and keep it fresh.
    //
    // Layout roots consume `calc(var(--vh, 1vh) * 100)` (and the raw
    // `var(--app-height)` where a px value is wanted). Because this script is
    // a synchronous <head> include on every page, --vh is set BEFORE first
    // paint — no flash, no stale first frame.
    //
    // orientationchange does not reliably emit a `resize`, and the new
    // dimensions aren't ready the instant it fires, so we re-read on a couple
    // of deferred ticks and broadcast a synthetic `resize`. That synthetic
    // event transparently drives every existing resize-consumer —
    // performance.js (chart canvas), vehicle-control.js (WebGL renderer),
    // map.js (Leaflet invalidateSize), and this file's own theme-picker
    // anchor — so canvases / maps / 3D re-measure on rotation without each
    // page needing its own orientation handler.
    function setViewportUnit() {
        var h = window.innerHeight;
        var root = document.documentElement;
        // Runs in <head> before <body> parses; <html> always exists by spec,
        // but guard anyway to mirror the innerHeight check and stay null-safe.
        if (!h || !root) return;
        root.style.setProperty('--vh', (h * 0.01) + 'px');
        root.style.setProperty('--app-height', h + 'px');
    }
    setViewportUnit();

    var vhDebounce = null;
    function onViewportResize() {
        if (vhDebounce) clearTimeout(vhDebounce);
        vhDebounce = setTimeout(setViewportUnit, 80);
    }
    window.addEventListener('resize', onViewportResize);

    function dispatchSyntheticResize() {
        try {
            window.dispatchEvent(new Event('resize'));
        } catch (e) {
            // Defensive: very old engines without the Event constructor.
            var ev = document.createEvent('Event');
            ev.initEvent('resize', true, false);
            window.dispatchEvent(ev);
        }
    }
    window.addEventListener('orientationchange', function () {
        // Pass 0 reflows instantly (dims may still be stale); the deferred
        // passes correct it once the WebView settles the post-rotation size.
        [0, 250].forEach(function (delay) {
            setTimeout(function () {
                setViewportUnit();
                dispatchSyntheticResize();
            }, delay);
        });
    });

    // ─── Step 1: instant first paint ────────────────────────────────────────
    function readStoredTheme() {
        try {
            var v = localStorage.getItem(STORAGE_KEY);
            if (v === 'dark' || v === 'light' || v === 'auto') return v;
        } catch (e) {}
        return DEFAULT_THEME;
    }

    function resolveEffective(theme) {
        if (theme === 'auto') {
            var mq = window.matchMedia && window.matchMedia('(prefers-color-scheme: light)');
            return mq && mq.matches ? 'light' : 'dark';
        }
        return theme === 'light' ? 'light' : 'dark';
    }

    function stamp(effective) {
        document.documentElement.setAttribute('data-theme', effective);
    }

    // The bootstrap runs at <script> include time — for the first-paint
    // guarantee, this file MUST be loaded synchronously in <head> BEFORE
    // any stylesheet that depends on the variables. (CSS files cascade
    // from the top down: if data-theme isn't on <html> yet when CSS parses,
    // the page paints dark, then re-paints light a moment later — visible
    // flash.)
    //
    // Inside the Android WebView, the AndroidBridge interface is injected
    // by WebViewFragment.kt; the fragment ALSO stamps `data-theme` from the
    // app's appearance setting on every page-load. The web picker is
    // pointless there (it would be immediately overridden) so we suppress
    // the picker UI and the server sync, and just leave the fragment's
    // stamp as the only theme source. Detection is done via a feature
    // probe (typeof AndroidBridge) — a tunneled / external browser doesn't
    // see this interface.
    var IN_APP_WEBVIEW = (typeof window !== 'undefined' && typeof window.AndroidBridge !== 'undefined');

    if (IN_APP_WEBVIEW) {
        // Inside the Android WebView the app theme wins. Read it
        // synchronously via AndroidBridge.getAppTheme() so the very first
        // paint already uses the right palette (no dark→light flash on
        // light-mode devices). The fragment ALSO re-stamps in
        // onPageFinished as a belt-and-suspenders against any race where
        // CSS evaluates before this script runs.
        try {
            var appTheme = window.AndroidBridge.getAppTheme();
            stamp(appTheme === 'light' ? 'light' : 'dark');
        } catch (e) {
            // Bridge probe failed — fall back to dark default. The
            // fragment's onPageFinished injection will correct it shortly.
            stamp('dark');
        }
    } else {
        var stored = readStoredTheme();
        stamp(resolveEffective(stored));
    }

    // ─── Step 2: server sync ────────────────────────────────────────────────
    // Defer the fetch until DOMContentLoaded so it doesn't block first paint.
    // Skipped inside the Android WebView (the app theme is the source of
    // truth there; syncing the web preference would let it flicker over
    // the app's value on the next data-theme stamp).
    function syncWithServer() {
        if (IN_APP_WEBVIEW || themeSelectedLocally) return;
        try {
            fetch('/api/settings/appearance', { credentials: 'same-origin' })
                .then(function (r) { return r.ok ? r.json() : null; })
                .then(function (j) {
                    // A late bootstrap response must not undo an explicit local choice.
                    if (themeSelectedLocally || !j || !j.theme) return;
                    var serverTheme = j.theme;
                    var local = readStoredTheme();
                    if (serverTheme !== local) {
                        try { localStorage.setItem(STORAGE_KEY, serverTheme); } catch (e) {}
                        stamp(resolveEffective(serverTheme));
                    }
                })
                .catch(function () { /* offline / no server — keep local */ });
        } catch (e) { /* fetch unavailable */ }
    }
    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', syncWithServer);
    } else {
        syncWithServer();
    }

    // ─── Step 3: system-mode listener ──────────────────────────────────────
    // Android owns the embedded theme, including subsequent appearance changes.
    if (!IN_APP_WEBVIEW && window.matchMedia) {
        var sysMq = window.matchMedia('(prefers-color-scheme: light)');
        var sysListener = function () {
            if (readStoredTheme() === 'auto') {
                stamp(resolveEffective('auto'));
            }
        };
        // Older Safari uses addListener instead of addEventListener.
        if (sysMq.addEventListener) sysMq.addEventListener('change', sysListener);
        else if (sysMq.addListener) sysMq.addListener(sysListener);
    }

    // ─── Step 4: public API ─────────────────────────────────────────────────
    window.BYD = window.BYD || {};
    window.BYD.theme = {
        /** "dark" | "light" | "auto" — the preference the user picked. */
        get: function () { return readStoredTheme(); },

        /**
         * Set a new theme. Persists locally (instant) AND to the server
         * (best-effort). If the server write fails, the local copy still
         * applies — an offline mode toggle survives the next page-load.
         *
         * @param value  "dark" | "light" | "auto"
         */
        set: function (value) {
            if (value !== 'dark' && value !== 'light' && value !== 'auto') return;
            themeSelectedLocally = true;
            try { localStorage.setItem(STORAGE_KEY, value); } catch (e) {}
            stamp(resolveEffective(value));
            try {
                fetch('/api/settings/appearance', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ theme: value })
                }).catch(function () { /* offline — local copy is still applied */ });
            } catch (e) {}
        },

        /** Re-apply the stored theme (e.g. after dynamic DOM changes). */
        apply: function () { stamp(resolveEffective(readStoredTheme())); }
    };

    // ─── Step 5: floating theme picker ──────────────────────────────────────
    // Mini-picker injected once per page so the user can toggle without
    // navigating to a settings panel. Its 48px target remains collision-free
    // with the camera top bar / vehicle-control bar by
    // anchoring to bottom-right with backdrop-filter glass.
    function injectPickerStyles() {
        if (document.getElementById('byd-theme-picker-style')) return;
        var s = document.createElement('style');
        s.id = 'byd-theme-picker-style';
        // Position is set inline by `applyPickerAnchor()` so per-page layout
        // hints (vehicle-control's vc-bar, live view's car selector) can
        // shift the picker out of the way without specificity wars. The
        // popup direction (`up` vs `down`) and horizontal alignment also
        // come from data attributes set by applyPickerAnchor().
        s.textContent = [
            '#bydThemePicker { position: fixed; z-index: 9000;',
            '   font-family: var(--family-sans, system-ui, sans-serif); }',
            '#bydThemePicker .byd-theme-fab {',
            '   width: 48px; height: 48px; border-radius: 50%;',
            '   display: flex; align-items: center; justify-content: center;',
            '   background: var(--bg-elevated, #1E1E24);',
            '   color: var(--text-primary, #fff);',
            '   border: 1px solid var(--border-default, rgba(255,255,255,0.1));',
            '   box-shadow: 0 4px 16px rgba(0,0,0,0.25);',
            '   cursor: pointer; transition: transform .15s ease, background .15s ease, opacity .15s ease;',
            '   -webkit-backdrop-filter: blur(12px); backdrop-filter: blur(12px); }',
            '#bydThemePicker .byd-theme-fab:hover { transform: scale(1.08); }',
            '#bydThemePicker .byd-theme-fab:active { transform: scale(0.94); }',
            '#bydThemePicker .byd-theme-fab:focus { outline: 2px solid var(--primary, #5DDBB6); outline-offset: 2px; }',
            '#bydThemePicker .byd-theme-fab svg { width: 18px; height: 18px; }',
            // Idle dim — fade the picker to 0.45 when the user isn\'t hovering
            // so it never competes with content underneath. Comes back to full
            // opacity on hover/focus AND while the popup is open.
            '#bydThemePicker:not(:hover):not(.open) .byd-theme-fab { opacity: 0.55; }',
            '#bydThemePicker .byd-theme-popup {',
            '   position: absolute; display: none; flex-direction: column;',
            '   padding: 6px; min-width: 140px;',
            '   background: var(--bg-elevated, #1E1E24);',
            '   border: 1px solid var(--border-default, rgba(255,255,255,0.1));',
            '   border-radius: 12px; box-shadow: 0 8px 24px rgba(0,0,0,0.3); }',
            // Popup anchored above the FAB (default).
            '#bydThemePicker[data-popup="up"] .byd-theme-popup { right: 0; bottom: 56px; }',
            // Popup anchored below the FAB (used when picker sits high on the page).
            '#bydThemePicker[data-popup="down"] .byd-theme-popup { right: 0; top: 56px; }',
            // Left-aligned variants (when picker is at left edge of screen).
            '#bydThemePicker[data-popup="up-left"] .byd-theme-popup { left: 0; bottom: 56px; }',
            '#bydThemePicker[data-popup="down-left"] .byd-theme-popup { left: 0; top: 56px; }',
            '#bydThemePicker.open .byd-theme-popup { display: flex; }',
            '#bydThemePicker .byd-theme-opt {',
            '   display: flex; align-items: center; min-height: 48px;',
            '   padding: 8px 12px; border-radius: 8px;',
            '   color: var(--text-secondary, #A1A1AA); font-size: 13px; font-weight: 500;',
            '   cursor: pointer; transition: background .12s ease, color .12s ease; }',
            '#bydThemePicker .byd-theme-opt + .byd-theme-opt { margin-top: 4px; }',
            '#bydThemePicker .byd-theme-opt > * + * { margin-left: 10px; }',
            '[dir="rtl"] #bydThemePicker .byd-theme-opt > * + * { margin-left: 0; margin-right: 10px; }',
            '#bydThemePicker .byd-theme-opt:hover {',
            '   background: var(--bg-hover, rgba(255,255,255,0.06));',
            '   color: var(--text-primary, #fff); }',
            '#bydThemePicker .byd-theme-opt.active {',
            '   background: var(--status-success-container, rgba(91, 211, 130, 0.14));',
            '   color: var(--primary, #5DDBB6); }',
            '#bydThemePicker .byd-theme-opt svg { width: 16px; height: 16px; flex-shrink: 0; }',
            // Docked in an app bar: a plain round icon button, popup below it.
            '#bydThemePicker.is-docked { position: relative; z-index: 60; flex: 0 0 auto; margin-left: 4px; }',
            '[dir="rtl"] #bydThemePicker.is-docked { margin-left: 0; margin-right: 4px; }',
            '.header-actions > #bydThemePicker.is-docked { margin: 0; }',
            '#bydThemePicker.is-docked .byd-theme-fab { width: 44px; height: 44px; border-color: transparent;',
            '   background: var(--well, rgba(255,255,255,0.06)); box-shadow: none;',
            '   -webkit-backdrop-filter: none; backdrop-filter: none; }',
            '.mobile-header > #bydThemePicker.is-docked .byd-theme-fab { background: transparent; }',
            '#bydThemePicker.is-docked:not(:hover):not(.open) .byd-theme-fab { opacity: 1; }',
            '#bydThemePicker.is-docked .byd-theme-fab:hover { transform: none; background: var(--state-hover, rgba(255,255,255,0.08)); }',
            '#bydThemePicker.is-docked .byd-theme-fab svg { width: 20px; height: 20px; }',
            '#bydThemePicker.is-docked[data-popup="down"] .byd-theme-popup,',
            '#bydThemePicker.is-docked[data-popup="down-left"] .byd-theme-popup { top: 52px; }'
        ].join(' ');
        document.head.appendChild(s);
    }

    /**
     * Smart placement so the FAB doesn\'t collide with per-page bottom bars
     * (vehicle-control\'s vc-bar tabbed control panel, events\' tab-bar,
     * live view\'s car selector). Detection is structural — we look for the
     * element classes the host pages use and shift the FAB accordingly,
     * rather than baking page names into the picker. Re-runs on resize so
     * landscape rotation on the head unit picks the right corner each time.
     */
    function isRtl() {
        return document.documentElement.getAttribute('dir') === 'rtl';
    }

    // English keeps the picker on the right, opposite the left sidebar.
    // Hebrew/Arabic flip it to the left, opposite the right sidebar, and
    // the menu opens inward so it does not run off the screen edge.
    function pinPickerEdge(wrap, px) {
        if (isRtl()) {
            wrap.style.left = px;
            wrap.style.right = '';
        } else {
            wrap.style.right = px;
            wrap.style.left = '';
        }
    }

    function popupSide(vertical) {
        return isRtl() ? vertical + '-left' : vertical;
    }

    // Bars pinned to the bottom of the viewport (bars moved to the top are
    // ignored). Returns the one reaching highest, so the picker clears all.
    function lowestStickyBar() {
        var els = document.querySelectorAll('.footer-bar, .mobile-nav, .tab-bar, .bottom-tabs, .app-bottom-nav');
        var vh = window.innerHeight || document.documentElement.clientHeight;
        var best = null, bestTop = vh;
        for (var i = 0; i < els.length; i++) {
            var r = els[i].getBoundingClientRect();
            if (!r.height || r.top < vh / 2) continue;
            if (r.top < bestTop) { bestTop = r.top; best = els[i]; }
        }
        return best;
    }

    function pickerDock() {
        if (document.querySelector('.vc-bar')) return null;
        var bars = document.querySelectorAll('.mobile-header, .page-header, [data-theme-dock]');
        for (var i = 0; i < bars.length; i++) {
            if (bars[i].getClientRects().length && getComputedStyle(bars[i]).visibility !== 'hidden') return bars[i];
        }
        return null;
    }

    function stickyCover(el) {
        var vh = window.innerHeight || document.documentElement.clientHeight;
        return Math.max(0, vh - el.getBoundingClientRect().top);
    }

    function applyPickerAnchor(wrap) {
        if (!wrap) return;
        // Reset all positioning properties; the branch below re-sets only
        // the ones that apply. Transform is reset too so a previous
        // mid-edge placement doesn\'t carry over to a corner placement.
        wrap.style.top = wrap.style.bottom = wrap.style.left = wrap.style.right = '';
        wrap.style.transform = '';

        // A visible app bar carries the picker, so it never floats over page
        // content: the phone bar below 769px, else the page header (in its
        // actions) or a [data-theme-dock] row.
        var dock = pickerDock();
        if (dock) {
            var slot = dock.querySelector('.header-actions') || dock;
            if (wrap.parentNode !== slot) slot.appendChild(wrap);
            wrap.classList.add('is-docked');
            wrap.setAttribute('data-popup', popupSide('down'));
            return;
        }
        if (wrap.classList.contains('is-docked')) {
            wrap.classList.remove('is-docked');
            document.body.appendChild(wrap);
        }

        // Ensure we have a MutationObserver watching for footer-bar /
        // mobile-nav appearing AFTER first mount. Without this, on
        // pages like recording.html / trips.html / surveillance.html
        // the footer-bar is added by per-page JS after DOMContentLoaded
        // — well after mountPicker runs — so the first applyPickerAnchor
        // sees no sticky bar and falls through to the bottom-right
        // default. The picker then visibly sits on top of the Apply
        // Changes button until the user hard-refreshes (which by chance
        // races the page-JS to mount the footer first).
        if (!wrap._domObs) {
            wrap._domObs = new MutationObserver(function () {
                // Coalesce — many pages add multiple sticky elements in
                // quick succession during init. 80ms throttle matches the
                // resize debounce.
                if (wrap._domObsTimer) clearTimeout(wrap._domObsTimer);
                wrap._domObsTimer = setTimeout(function () {
                    applyPickerAnchor(wrap);
                }, 80);
            });
            wrap._domObs.observe(document.body, { childList: true, subtree: true });
        }

        // Vehicle Control — keep on the RIGHT (per design), but stay clear
        // of the 3D Surround button at top:56-100 and the vc-bar tab panel
        // at bottom (which has an expandable panel that grows up to ~200px
        // tall). Mid-height on the right edge sits inside the empty 3D
        // viewport area between the secondary status row and the control
        // bar. Popup opens upward so it never clips the secondary row.
        if (document.querySelector('.vc-bar')) {
            wrap.style.top = '50%';
            pinPickerEdge(wrap, '14px');
            wrap.style.transform = 'translateY(-50%)';
            wrap.setAttribute('data-popup', popupSide('up'));
            return;
        }

        // Events / Trips / Notifications / Recording / Surveillance — these
        // are scrollable list/form pages with a top filter bar and (on mobile)
        // a bottom mobile-nav OR a sticky `.footer-bar` Apply-Changes panel
        // OR the bottom-tabs bar from app-tabs.js (which also hosts the
        // relocated Apply button via .bottom-tab-action). The footer-bar
        // grows with `padding-bottom: calc(12px + 40px + safe-area)` on
        // mobile (~108px tall), which means the FAB landed INSIDE the
        // footer-bar overlapping the Apply Changes button. Same risk on
        // pages with .bottom-tabs (recording/surveillance/events/trips):
        // the picker falls through to default bottom-right and lands ON
        // TOP of the Apply slot inside the tab bar. Match either chrome
        // and measure its actual rendered height + 12px clearance so the
        // picker always sits above whatever sticky chrome the page has.
        var stickyBottom = lowestStickyBar();
        if (stickyBottom) {
            var stickyH = stickyCover(stickyBottom);
            // Defensive minimum — if the bar hasn't laid out yet (zero
            // height), use 80px as the legacy fallback so the picker still
            // clears a typical mobile-nav. The ResizeObserver below also
            // re-measures once layout completes.
            var clearance = Math.max(stickyH + 12, 80);
            wrap.style.bottom = 'calc(' + clearance + 'px + env(safe-area-inset-bottom, 0px))';
            pinPickerEdge(wrap, '16px');
            wrap.setAttribute('data-popup', popupSide('up'));
            // Re-measure when the sticky bar resizes (Apply Changes button
            // toggling disabled state, footer becoming visible, soft keyboard
            // appearing). Stash the observer on the wrap so re-runs of
            // applyPickerAnchor don't stack duplicate observers.
            if (typeof ResizeObserver !== 'undefined' && !wrap._stickyRO) {
                wrap._stickyRO = new ResizeObserver(function () {
                    var h = stickyCover(stickyBottom);
                    var c = Math.max(h + 12, 80);
                    wrap.style.bottom = 'calc(' + c + 'px + env(safe-area-inset-bottom, 0px))';
                });
                wrap._stickyRO.observe(stickyBottom);
            }
            return;
        }

        // Default — bottom corner opposite the sidebar, popup opens upward.
        wrap.style.bottom = 'calc(16px + env(safe-area-inset-bottom, 0px))';
        pinPickerEdge(wrap, '16px');
        wrap.setAttribute('data-popup', popupSide('up'));
    }

    function buildPickerDom() {
        if (document.getElementById('bydThemePicker')) return;
        var lang = (window.BYD && window.BYD.i18n) ? window.BYD.i18n.t : null;
        var t = function (key, fallback) {
            if (!lang) return fallback;
            var v = lang(key);
            return v && v !== key ? v : fallback;
        };
        var wrap = document.createElement('div');
        wrap.id = 'bydThemePicker';
        // Default popup direction; applyPickerAnchor() may override.
        wrap.setAttribute('data-popup', 'up');
        wrap.innerHTML =
            '<button class="byd-theme-fab" type="button" aria-label="' + t('theme.picker_aria', 'Theme') + '" data-i18n-attr="aria-label:theme.picker_aria">' +
              '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">' +
                '<circle cx="12" cy="12" r="4"></circle>' +
                '<path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M4.93 19.07l1.41-1.41M17.66 6.34l1.41-1.41"/>' +
              '</svg>' +
            '</button>' +
            '<div class="byd-theme-popup" role="menu">' +
              '<div class="byd-theme-opt" data-theme="dark" role="menuitem">' +
                '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/></svg>' +
                '<span>' + t('theme.dark', 'Dark') + '</span>' +
              '</div>' +
              '<div class="byd-theme-opt" data-theme="light" role="menuitem">' +
                '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="5"/><path d="M12 1v2M12 21v2M4.22 4.22l1.42 1.42M18.36 18.36l1.42 1.42M1 12h2M21 12h2M4.22 19.78l1.42-1.42M18.36 5.64l1.42-1.42"/></svg>' +
                '<span>' + t('theme.light', 'Light') + '</span>' +
              '</div>' +
              '<div class="byd-theme-opt" data-theme="auto" role="menuitem">' +
                '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="9"/><path d="M12 3v18"/><path d="M12 3a9 9 0 0 1 0 18z" fill="currentColor"/></svg>' +
                '<span>' + t('theme.auto', 'Auto') + '</span>' +
              '</div>' +
            '</div>';
        document.body.appendChild(wrap);

        var fab = wrap.querySelector('.byd-theme-fab');
        var opts = wrap.querySelectorAll('.byd-theme-opt');
        var refresh = function () {
            var cur = window.BYD.theme.get();
            for (var i = 0; i < opts.length; i++) {
                opts[i].classList.toggle('active', opts[i].dataset.theme === cur);
            }
        };
        refresh();
        fab.addEventListener('click', function (e) {
            e.stopPropagation();
            wrap.classList.toggle('open');
            refresh();
        });
        opts.forEach(function (o) {
            o.addEventListener('click', function () {
                window.BYD.theme.set(o.dataset.theme);
                refresh();
                wrap.classList.remove('open');
            });
        });
        document.addEventListener('click', function (e) {
            if (!wrap.contains(e.target)) wrap.classList.remove('open');
        });
        // Initial placement; recompute on resize so landscape ↔ portrait
        // rotation on the head unit picks the right corner each time.
        applyPickerAnchor(wrap);
        var anchorTimer = null;
        window.addEventListener('resize', function () {
            if (anchorTimer) clearTimeout(anchorTimer);
            anchorTimer = setTimeout(function () { applyPickerAnchor(wrap); }, 80);
        });
        // Language can flip dir after the picker has already mounted.
        if (!document.documentElement._themeDirObs) {
            document.documentElement._themeDirObs = new MutationObserver(function () {
                applyPickerAnchor(wrap);
            });
            document.documentElement._themeDirObs.observe(document.documentElement, {
                attributes: true,
                attributeFilter: ['dir']
            });
        }
    }

    function mountPicker() {
        // Skip on login (no body yet during head load) — runs after DOMContentLoaded.
        // Skip if a host page explicitly opted out by setting body[data-no-theme-picker].
        // Skip inside the Android WebView — the app's Settings → Appearance
        // panel is the source of truth there; showing a redundant web picker
        // that gets overridden on next page-load would just confuse users.
        if (IN_APP_WEBVIEW) return;
        if (document.body && document.body.hasAttribute('data-no-theme-picker')) return;
        if (!document.body) return;
        injectPickerStyles();
        buildPickerDom();
    }
    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', mountPicker);
    } else {
        mountPicker();
    }

    // ─── Step 6: dynamic favicon / brand-logo selection ────────────────
    // Two icon families:
    //   • Baked tile (app-icon-{light,dark}.webp) — bg + glyph, used for
    //     favicon / apple-touch-icon where the surface has to be self-contained.
    //   • Transparent glyph (app-icon-glyph-{light,dark}.webp) — alpha + glyph
    //     only, used for in-page .brand-logo so the container can paint its
    //     own background from design-system tokens (no luminance mismatch).
    function applyThemeIcons(effective) {
        try {
            var isDark = (effective === 'dark');
            var tile = isDark ? '/shared/app-icon-dark.webp'        : '/shared/app-icon-light.webp';
            var glyph = isDark ? '/shared/app-icon-glyph-dark.webp' : '/shared/app-icon-glyph-light.webp';
            var fav = document.querySelector('link[rel~="icon"]');
            var at = document.querySelector('link[rel~="apple-touch-icon"]');
            var imgs = document.querySelectorAll('.brand-logo img');
            if (fav) fav.href = tile;
            if (at) at.href = tile;
            for (var i = 0; i < imgs.length; i++) imgs[i].src = glyph;
        } catch (e) { console.warn('applyThemeIcons', e); }
    }

    // Expose so late-mounted markup (sidebar injected by app-shell.js after
    // DOMContentLoaded) can re-apply once its <img> elements exist.
    window.BYD.theme.applyIcons = function () {
        var v = document.documentElement.getAttribute('data-theme');
        applyThemeIcons(v === 'light' ? 'light' : 'dark');
    };

    // ─── Step 7: Leaflet tile-layer theming ─────────────────────────────
    // Every embedded map uses the same keyless OSM.de raster tiles. Filtering
    // the layer gives day/night styling without fetching a second tile set.
    var TILE_URL = 'https://tile.openstreetmap.de/{z}/{x}/{y}.png';
    // Built when a map attaches, since this file runs before the catalog loads. Leaflet sets
    // the credit with innerHTML, so the words are escaped; data-i18n lets hydrate() retranslate
    // the link when the catalog arrives or the language changes.
    function tileAttribution() {
        var i18n = window.BYD && window.BYD.i18n;
        var v = i18n && i18n.t ? i18n.t('map.osm_contributors') : null;
        var words = v && v !== 'map.osm_contributors' ? v : 'OpenStreetMap contributors';
        var safe = String(words).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
        return '&copy; <a href="https://www.openstreetmap.org/copyright" data-i18n="map.osm_contributors">' +
            safe + '</a>';
    }
    function tileFilterForTheme() {
        return document.documentElement.getAttribute('data-theme') === 'light'
            ? 'saturate(.62) brightness(1.04) contrast(.93)'
            : 'invert(.91) hue-rotate(180deg) brightness(.66) contrast(.92) saturate(.68)';
    }
    function applyTileTheme(layer) {
        var container = layer && layer.getContainer && layer.getContainer();
        if (!container) return;
        var filter = tileFilterForTheme();
        container.style.filter = filter;
        container.style.webkitFilter = filter;
    }
    // Tiles come from the internet. Without a connection the map stayed blank with no
    // explanation, so say why until the first tile arrives.
    var TILE_TIMEOUT_MS = 20000;
    function mapOfflineText() {
        var i18n = window.BYD && window.BYD.i18n;
        var v = i18n && i18n.t ? i18n.t('map.tiles_unavailable') : null;
        return v && v !== 'map.tiles_unavailable' ? v : 'Map unavailable: check the internet connection';
    }
    function watchTileFailures(map, layer) {
        var notice = null;
        var loaded = false;
        function show() {
            if (loaded || notice) return;
            var box = map.getContainer && map.getContainer();
            if (!box) return;
            notice = document.createElement('div');
            notice.className = 'byd-map-offline';
            notice.setAttribute('role', 'status');
            notice.textContent = mapOfflineText();
            notice.style.cssText = 'position:absolute;left:50%;top:50%;transform:translate(-50%,-50%);' +
                'z-index:450;max-width:80%;padding:8px 12px;border-radius:8px;text-align:center;' +
                'pointer-events:none;font:13px/1.35 var(--family-sans,sans-serif);' +
                'background:var(--bg-elevated,rgba(0,0,0,.72));color:var(--text-primary,#fff);';
            box.appendChild(notice);
        }
        // A request that hangs (no route, stalled proxy) never fires tileerror.
        var timer = setTimeout(show, TILE_TIMEOUT_MS);
        layer.on('tileerror', show);
        layer.on('tileload', function () {
            loaded = true;
            clearTimeout(timer);
            if (notice) { notice.remove(); notice = null; }
        });
        map.on('remove', function () { clearTimeout(timer); });
    }

    function mapTwoFingerText() {
        var i18n = window.BYD && window.BYD.i18n;
        var v = i18n && i18n.t ? i18n.t('map.two_finger_hint') : null;
        return v && v !== 'map.two_finger_hint' ? v : 'Use two fingers to move the map';
    }
    // Phone and tablet browsers only: the car app keeps one-finger panning.
    // hover: none also covers stylus touchscreens, which report pointer: fine.
    function isPhoneTouch() {
        if (typeof window.AndroidBridge !== 'undefined' ||
            document.documentElement.getAttribute('data-android-embed') === '1') return false;
        if (!window.matchMedia || !(navigator.maxTouchPoints > 0)) return false;
        return window.matchMedia('(pointer: coarse)').matches || window.matchMedia('(hover: none)').matches;
    }
    // A map inside a scrolling phone page traps every swipe that starts on it.
    // Without one-finger drag Leaflet sets touch-action: pan-x pan-y, so the
    // page scrolls; two fingers still move and zoom the map (TouchZoom).
    function scrollSafeTouch(map) {
        if (!map.dragging || !map.touchZoom || !map.touchZoom.enabled() || !isPhoneTouch()) return;
        map.dragging.disable();
        var box = map.getContainer();
        var hint = null;
        var timer = null;
        function hide() {
            clearTimeout(timer);
            if (hint) hint.style.display = 'none';
        }
        function onMove(e) {
            // A page that re-enables one-finger drag (full-screen map) needs no hint.
            if (e.touches.length !== 1 || map.dragging.enabled()) { hide(); return; }
            if (!hint) {
                hint = document.createElement('div');
                hint.className = 'map-touch-hint';
                hint.textContent = mapTwoFingerText();
                hint.style.cssText = 'position:absolute;left:50%;top:50%;transform:translate(-50%,-50%);' +
                    'z-index:900;max-width:80%;padding:8px 12px;border-radius:8px;text-align:center;' +
                    'pointer-events:none;font:13px/1.35 var(--family-sans,sans-serif);' +
                    'background:var(--bg-elevated,rgba(0,0,0,.72));color:var(--text-primary,#fff);';
                box.appendChild(hint);
            }
            hint.style.display = '';
            clearTimeout(timer);
            timer = setTimeout(hide, 1500);
        }
        function onStart(e) {
            if (e.touches.length > 1) hide();
        }
        box.addEventListener('touchmove', onMove, { passive: true });
        box.addEventListener('touchstart', onStart, { passive: true });
        // Trips re-creates its maps in the same container: leave nothing behind.
        map.on('remove', function () {
            clearTimeout(timer);
            box.removeEventListener('touchmove', onMove, { passive: true });
            box.removeEventListener('touchstart', onStart, { passive: true });
            if (hint && hint.parentNode) hint.parentNode.removeChild(hint);
        });
    }
    window.BYD.theme.isPhoneTouch = isPhoneTouch;

    /**
     * Attach the shared OSM.de layer and keep its filter in sync with the
     * current theme. The caller still owns the map and layer lifecycle.
     * Every web map comes through here, so it also makes phone touch
     * scroll-safe (see scrollSafeTouch).
     */
    window.BYD.theme.attachMapTiles = function (map) {
        if (!map || typeof L === 'undefined') return null;
        if (!map.attributionControl) {
            map.attributionControl = L.control.attribution({
                position: 'bottomright',
                prefix: false
            }).addTo(map);
        }
        var layer = L.tileLayer(TILE_URL, {
            maxZoom: 19,
            attribution: tileAttribution()
        });
        layer.addTo(map);
        applyTileTheme(layer);
        watchTileFailures(map, layer);
        scrollSafeTouch(map);
        var obs = new MutationObserver(function () {
            try { applyTileTheme(layer); }
            catch (e) { /* map may be mid-teardown — ignore */ }
        });
        obs.observe(document.documentElement, { attributes: true, attributeFilter: ['data-theme'] });
        map.on('remove', function () { obs.disconnect(); });
        return layer;
    };

    // Initial apply (favicon only — brand-logo imgs may not exist yet) and
    // observe future data-theme changes.
    try {
        window.BYD.theme.applyIcons();
        // Re-apply on DOMContentLoaded so any markup injected synchronously
        // during parse (or by scripts running before us) picks up the right
        // icon. app-shell.js also calls BYD.theme.applyIcons() after mount.
        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', window.BYD.theme.applyIcons);
        } else {
            window.BYD.theme.applyIcons();
        }
        var mo = new MutationObserver(function (mutations) {
            mutations.forEach(function (m) {
                if (m.attributeName === 'data-theme') {
                    window.BYD.theme.applyIcons();
                }
            });
        });
        mo.observe(document.documentElement, { attributes: true });
    } catch (e) { /* noop */ }
})();
