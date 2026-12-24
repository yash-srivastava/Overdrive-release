/**
 * BYD Champ - Core Module
 * Shared utilities, status polling, and toast notifications
 */

window.BYD = window.BYD || {};

/**
 * i18n runtime — ES5-compatible (Chrome 58 / Android 7.1 head-unit).
 *
 * Usage:
 *   BYD.i18n.t('nav.live_view')                 // → "Live View"
 *   BYD.i18n.t('trip.tier_score', {score: 85})  // → "Score: 85"
 *   BYD.i18n.plural('trip.stored', count)       // pluralized
 *   <span data-i18n="nav.events">Events</span>  // hydrated by BYD.i18n.hydrate(root)
 *   <input data-i18n-attr="placeholder:auth.code_placeholder">
 *
 * Why a custom runtime instead of i18next:
 *   - APK perf budget; i18next + Intl.PluralRules polyfill ~80KB minified.
 *   - Chrome 58 lacks Intl.PluralRules and modern template strings; we hand-roll
 *     plural rules from CLDR for our supported langs (~3KB total).
 *   - One synchronous load before first paint avoids the flash-of-English.
 */
BYD.i18n = (function () {
    var SUPPORTED = [
        'en', 'zh-CN', 'zh-TW', 'pt-BR', 'es', 'de', 'fr', 'it',
        'nb', 'nl', 'ja', 'ko', 'th', 'vi', 'hi', 'tr', 'ru', 'ar', 'cs', 'he'
    ];
    var DEFAULT_LANG = 'en';
    var STORAGE_KEY = 'overdrive_locale';

    // Right-to-left locales. Drives <html dir="rtl">.
    var RTL_LANGS = { 'ar': true, 'he': true };

    // Native-script display labels (sidebar picker shows these — no flags by design).
    var DISPLAY_NAMES = {
        'en':    'English',
        'zh-CN': '简体中文',
        'zh-TW': '繁體中文',
        'pt-BR': 'Português (Brasil)',
        'es':    'Español',
        'de':    'Deutsch',
        'fr':    'Français',
        'it':    'Italiano',
        'nb':    'Norsk',
        'nl':    'Nederlands',
        'ja':    '日本語',
        'ko':    '한국어',
        'th':    'ไทย',
        'vi':    'Tiếng Việt',
        'hi':    'हिन्दी',
        'tr':    'Türkçe',
        'ru':    'Русский',
        'ar':    'العربية',
        'cs':    'Čeština',
        'he':    'עברית'
    };

    // CLDR plural rules condensed to two-form (one/other) and language-specific quirks.
    // Returns 'one', 'few', 'many', or 'other' so translation files can carry a
    // matching nested object for any plural-aware key.
    function pluralRule(lang, n) {
        n = Math.abs(n);
        var i = Math.floor(n);
        switch (lang) {
            case 'zh-CN': case 'zh-TW': case 'ja': case 'ko': case 'th': case 'vi':
                return 'other';                            // no plural distinction
            case 'fr': case 'pt-BR':
                return n < 2 ? 'one' : 'other';            // 0 and 1 are singular
            case 'tr':
                return 'other';                            // optional plural marker, treat all as other
            case 'hi':
                return n === 0 || n === 1 ? 'one' : 'other';
            case 'cs':
                if (n === 1) return 'one';
                if (n === i && i >= 2 && i <= 4) return 'few';
                return n === i ? 'other' : 'many';
            case 'ru':
                // Russian / Slavic three-form plural per CLDR:
                //   one  → ends in 1 but not 11           (1, 21, 31, ...; not 11)
                //   few  → ends in 2-4 but not 12-14      (2-4, 22-24, ...; not 12-14)
                //   many → ends in 0, 5-9, or 11-14       (0, 5-20, 25-30, ...)
                var mod10 = i % 10;
                var mod100 = i % 100;
                if (mod10 === 1 && mod100 !== 11) return 'one';
                if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) return 'few';
                return 'many';
            case 'ar':
                // Arabic six-form plural per CLDR. If a catalog entry only
                // carries one/other (the common case), plural()'s lookup falls
                // back to `other`, so these extra forms are harmless until a
                // translator supplies zero/two/few/many for a key.
                //   zero → 0        two → 2
                //   few  → n%100 in 3..10        many → n%100 in 11..99
                //   one  → 1        other → everything else (incl. fractions)
                if (n === 0) return 'zero';
                if (n === 1) return 'one';
                if (n === 2) return 'two';
                var arMod100 = i % 100;
                if (arMod100 >= 3 && arMod100 <= 10) return 'few';
                if (arMod100 >= 11 && arMod100 <= 99) return 'many';
                return 'other';
            case 'he':
                // Hebrew CLDR: one = 1, two = 2, other = rest (incl. 0).
                if (n === 1) return 'one';
                if (n === 2) return 'two';
                return 'other';
            default:
                // en, es, de, it, nb, nl
                return n === 1 ? 'one' : 'other';
        }
    }

    var state = {
        lang: DEFAULT_LANG,
        catalog: {},          // flat key → string OR { one, other, ... }
        // English fallback catalog — populated once on first non-en load
        // so t() can fall back when a key is missing from the active
        // locale. Keeps the UI legible between feature ship and NLLB
        // translation pass landing.
        enCatalog: null,
        loaded: false,
        loadingPromise: null,
        loadRevision: 0,
        listeners: []
    };

    /** Normalise an arbitrary BCP-47 tag to our supported set, with sensible fallbacks. */
    function resolveLang(raw) {
        if (!raw) return DEFAULT_LANG;
        // Exact match first
        for (var i = 0; i < SUPPORTED.length; i++) {
            if (SUPPORTED[i].toLowerCase() === raw.toLowerCase()) return SUPPORTED[i];
        }
        // Region fallback: zh-Hans → zh-CN, zh-Hant → zh-TW, pt → pt-BR, etc.
        var lower = raw.toLowerCase();
        if (lower.indexOf('zh-hans') === 0 || lower === 'zh-cn' || lower === 'zh') return 'zh-CN';
        if (lower.indexOf('zh-hant') === 0 || lower === 'zh-tw' || lower === 'zh-hk') return 'zh-TW';
        if (lower.indexOf('pt') === 0) return 'pt-BR';
        if (lower.indexOf('no') === 0 || lower.indexOf('nn') === 0) return 'nb';
        if (lower === 'iw' || lower.indexOf('iw-') === 0) return 'he';
        // Bare-language fallback
        var bare = lower.split('-')[0];
        for (var j = 0; j < SUPPORTED.length; j++) {
            if (SUPPORTED[j].toLowerCase().split('-')[0] === bare) return SUPPORTED[j];
        }
        return DEFAULT_LANG;
    }

    function detectFromBrowser() {
        if (navigator.languages && navigator.languages.length) {
            for (var i = 0; i < navigator.languages.length; i++) {
                var resolved = resolveLang(navigator.languages[i]);
                if (resolved !== DEFAULT_LANG || navigator.languages[i].indexOf('en') === 0) {
                    return resolved;
                }
            }
        }
        return resolveLang(navigator.language);
    }

    function getStored() {
        try { return localStorage.getItem(STORAGE_KEY); } catch (e) { return null; }
    }
    function setStored(lang) {
        try { localStorage.setItem(STORAGE_KEY, lang); } catch (e) { /* private mode */ }
    }

    // The active non-English catalog, kept in localStorage so the next page
    // load can translate synchronously instead of painting the English HTML
    // and swapping text in after the fetch. One entry only; CATALOG_LANG_KEY
    // names the active language for theme.js, which runs before this file and
    // has no resolveLang().
    var CATALOG_CACHE_PREFIX = 'overdrive_i18n_catalog_';
    var CATALOG_LANG_KEY = 'overdrive_i18n_catalog_lang';
    function readCachedCatalog(lang) {
        try {
            var raw = localStorage.getItem(CATALOG_CACHE_PREFIX + lang);
            return raw ? JSON.parse(raw) : null;
        } catch (e) { return null; }
    }
    function writeCachedCatalog(lang, cat) {
        // Never the English fallback: a stale copy would hide keys added since
        // behind raw key names in script-built text (see init()).
        if (!cat || lang === DEFAULT_LANG || lang !== state.lang) return;
        try {
            for (var i = localStorage.length - 1; i >= 0; i--) {
                var k = localStorage.key(i);
                if (k && k.indexOf(CATALOG_CACHE_PREFIX) === 0 && k !== CATALOG_LANG_KEY
                        && k !== CATALOG_CACHE_PREFIX + lang) localStorage.removeItem(k);
            }
            localStorage.setItem(CATALOG_CACHE_PREFIX + lang, JSON.stringify(cat));
        } catch (e) { /* quota / private mode */ }
    }
    function noteActiveLang(lang) {
        try { localStorage.setItem(CATALOG_LANG_KEY, lang); } catch (e) { /* private mode */ }
    }
    /** The app bundle's catalog; null outside the app. */
    function bundledCatalog(lang) {
        try {
            if (window.AndroidBridge
                    && typeof window.AndroidBridge.getI18nCatalog === 'function') {
                var bundled = window.AndroidBridge.getI18nCatalog(lang);
                if (bundled) return JSON.parse(bundled);
            }
        } catch (e) { /* no bundle */ }
        return null;
    }
    // Single-use handoff from early hydration. Only immutable APK data qualifies;
    // a localStorage catalog must still be refreshed, even inside the app if the
    // bridge was unavailable during early paint.
    var earlyBundle = null;

    /** Fetch the catalog JSON for `lang`. Falls back to en on failure. */
    function fetchCatalog(lang) {
        // Reuse the parsed APK catalog from this document, not a browser cache.
        // Consume the handoff even on a language mismatch so old catalogs are
        // not retained after a locale change.
        var prepared = earlyBundle;
        earlyBundle = null;
        if (prepared && prepared.lang === lang) return Promise.resolve(prepared.catalog);
        // The embedded WebView can read the APK asset directly. This avoids a
        // stale or unavailable daemon extract under /data/local/tmp/web/i18n.
        var bundled = bundledCatalog(lang);
        if (bundled) return Promise.resolve(bundled);
        return fetch('/i18n/' + lang + '.json', { cache: 'no-cache' })
            .then(function (r) {
                if (!r.ok) throw new Error('catalog ' + lang + ' http ' + r.status);
                return r.json();
            })
            .then(function (cat) { writeCachedCatalog(lang, cat); return cat; })
            .catch(function () {
                if (lang === DEFAULT_LANG) return {};
                // Same { cache: 'no-cache' } as the primary fetch above. The daemon
                // serves /i18n/*.json with `public, max-age=86400`, so without it a
                // browser could hold a day-old English catalog — and since init()
                // now WAITS on this catalog to supply the fallback for keys missing
                // from a locale, a stale copy means missing dropdown labels persist
                // for up to 24h after an app update that added them.
                return fetch('/i18n/' + DEFAULT_LANG + '.json', { cache: 'no-cache' })
                    .then(function (r) { return r.json(); });
            });
    }

    /** Look up a dotted key inside a nested catalog. */
    function lookup(catalog, key) {
        if (catalog[key] != null) return catalog[key];   // flat hit
        var parts = key.split('.');
        var cur = catalog;
        for (var i = 0; i < parts.length; i++) {
            if (cur == null) return null;
            cur = cur[parts[i]];
        }
        return cur == null ? null : cur;
    }

    /** {var} interpolation. Missing vars are left as-is so missing data is visible. */
    function interpolate(str, vars) {
        if (!vars || typeof str !== 'string') return str;
        return str.replace(/\{(\w+)\}/g, function (match, name) {
            return vars[name] != null ? vars[name] : match;
        });
    }

    function t(key, vars) {
        var val = lookup(state.catalog, key);
        if (val == null) {
            // No translation available in the active locale. Try the en
            // catalog as a fallback — without this, a key newly added to
            // en.json (e.g. a feature added between translation passes)
            // would render as the raw key string in every non-English
            // locale until the NLLB run lands. The en catalog is the only
            // one guaranteed to have every key by convention.
            //
            // Distinct sentinel returns:
            //   - null  : nothing yet (catalog still loading) → hydrate
            //             keeps the existing default text in the DOM.
            //   - key   : catalog loaded, key missing in BOTH active and
            //             en catalogs → dev-visible miss indicator.
            if (!state.loaded) return null;
            if (state.lang !== 'en' && state.enCatalog) {
                var enVal = lookup(state.enCatalog, key);
                if (enVal != null) {
                    if (typeof enVal === 'object' && enVal.other) enVal = enVal.other;
                    return interpolate(enVal, vars);
                }
            }
            return key;
        }
        if (typeof val === 'object' && val.other) val = val.other;
        return interpolate(val, vars);
    }

    /**
     * Resolve a manifest model name through the active locale when a market
     * uses a different badge. The manifest id remains canonical, so persisted
     * selections and downloaded GLBs are unaffected by localized branding.
     */
    function modelName(modelId, fallback) {
        var rawId = modelId == null ? '' : String(modelId);
        var normalized = rawId.toLowerCase().replace(/[^a-z0-9]+/g, '_');
        if (normalized) {
            var key = 'vehicle.model_name_' + normalized;
            var translated = t(key);
            if (translated != null && translated !== key) return translated;
        }
        return fallback || rawId;
    }

    function plural(key, count, vars) {
        var val = lookup(state.catalog, key);
        if (val == null) return key;
        if (typeof val === 'string') return interpolate(val, vars);
        var rule = pluralRule(state.lang, count);
        var pick = val[rule] != null ? val[rule] : (val.other != null ? val.other : val.one);
        if (pick == null) return key;
        var merged = { count: count };
        if (vars) for (var k in vars) if (vars.hasOwnProperty(k)) merged[k] = vars[k];
        return interpolate(pick, merged);
    }

    /**
     * Walk `root` and rewrite element text per [data-i18n] / attribute per
     * [data-i18n-attr="attr1:key1;attr2:key2"]. Idempotent — safe to call
     * many times. Stores the original key in dataset so subsequent language
     * switches re-translate from the catalog rather than the previous render.
     */
    function hydrate(root) {
        root = root || document;
        var nodes = root.querySelectorAll('[data-i18n]');
        for (var i = 0; i < nodes.length; i++) {
            var n = nodes[i];
            var key = n.getAttribute('data-i18n');
            var translated = t(key);
            // null = catalog not loaded yet → leave existing text alone, the
            // listener fired on catalog-ready will re-hydrate. Don't write
            // raw keys to DOM.
            if (translated == null || translated === key) continue;
            // If the node has children other than the original text, only replace its
            // first text node so we don't blow away nested icons/SVGs (e.g. nav links).
            if (n.children.length > 0) {
                var replaced = false;
                for (var c = 0; c < n.childNodes.length; c++) {
                    var child = n.childNodes[c];
                    if (child.nodeType === 3 && child.nodeValue.replace(/\s/g, '').length > 0) {
                        child.nodeValue = translated;
                        replaced = true;
                        break;
                    }
                }
                if (!replaced) n.appendChild(document.createTextNode(translated));
            } else {
                n.textContent = translated;
            }
        }
        var attrNodes = root.querySelectorAll('[data-i18n-attr]');
        for (var j = 0; j < attrNodes.length; j++) {
            var an = attrNodes[j];
            var spec = an.getAttribute('data-i18n-attr').split(';');
            for (var s = 0; s < spec.length; s++) {
                var pair = spec[s].split(':');
                if (pair.length === 2) {
                    var translatedAttr = t(pair[1].trim());
                    if (translatedAttr != null
                            && translatedAttr !== pair[1].trim()) {
                        an.setAttribute(pair[0].trim(), translatedAttr);
                    }
                }
            }
        }
        // Update <html lang="..."> so screen readers and CSS :lang() work.
        if (document.documentElement) {
            document.documentElement.setAttribute('lang', state.lang);
            // RTL scripts need <html dir="rtl"> so the browser mirrors the
            // (start/end-based) layout. Set it explicitly so switching away
            // from Arabic or Hebrew restores 'ltr' in the same WebView.
            document.documentElement.setAttribute('dir', RTL_LANGS[state.lang] ? 'rtl' : 'ltr');
        }
    }

    function onChange(fn) { state.listeners.push(fn); }
    function notify() {
        for (var i = 0; i < state.listeners.length; i++) {
            try { state.listeners[i](state.lang); } catch (e) { console.error('[i18n]', e); }
        }
    }

    // True when the page is loaded inside the Android WebView (the app
     // shell injects a JavascriptInterface called AndroidBridge). The locale
     // policy differs between the two contexts:
     //
     //   In-app WebView   — the APP's locale is the source of truth. Any
     //                      web-side picker change is pushed to the server
     //                      (which writes the app-side LocaleManager); the
     //                      server's value is also pulled in via /status so
     //                      flipping language in the Android Settings panel
     //                      live-syncs the WebView.
     //   External tunnel  — the BROWSER's localStorage is the source of
     //                      truth. The picker writes only locally; we do
     //                      NOT post to the server (would cross-pollute
     //                      the app's locale) and we do NOT honour
     //                      `status.locale` overrides (that's the app's
     //                      preference, not ours).
     //
     // This keeps the two locales fully separated, matching the design
     // already in place for the theme picker.
    function inAppWebView() {
        return typeof window !== 'undefined' && typeof window.AndroidBridge !== 'undefined';
    }

    /**
     * Switch active language. Always persists locally. Server persistence
     * splits two ways:
     *   In-app WebView  → POST /api/i18n/lang (writes the app's
     *                     LocaleManager so server-emitted strings match).
     *   External tunnel → POST /api/settings/appearance with {locale}
     *                     (writes a SEPARATE web-only locale into the
     *                     unified config). Survives tunnel-URL rotation:
     *                     each new zrok session is a fresh origin so
     *                     localStorage alone is not enough.
     * Either way, server writes are fire-and-forget; the catalog refetch
     * is the only thing the UI waits on.
     */
    function setLang(lang, options) {
        options = options || {};
        var resolved = resolveLang(lang);
        if (resolved === state.lang && state.loaded) return Promise.resolve();
        state.lang = resolved;
        noteActiveLang(resolved);
        var revision = ++state.loadRevision;
        setStored(resolved);
        // A server/native-origin update has already been persisted. Do not
        // echo it back: an in-flight stale /status response could otherwise
        // overwrite the newer app selection in the daemon.
        if (options.persist !== false) {
            if (inAppWebView()) {
                try { fetch('/api/i18n/lang', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ lang: resolved })
                }); } catch (e) {}
            } else {
                try { fetch('/api/settings/appearance', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ locale: resolved })
                }); } catch (e) {}
            }
        }
        return fetchCatalog(resolved).then(function (cat) {
            // Locale changes can race catalog fetches. Only the latest request
            // may publish a catalog or notify subscribers.
            if (revision !== state.loadRevision || state.lang !== resolved) return;
            state.catalog = cat || {};
            state.loaded = true;
            // AWAIT the en fallback before hydrate/notify, for the same reason
            // init() does: an onChange subscriber re-renders imperative text
            // (dropdown <option>s) that no later hydrate() can repair, so the
            // fallback has to be in place BEFORE we wake them.
            var fallbackReady = (resolved !== 'en' && state.enCatalog == null)
                ? fetchCatalog('en').then(function (enCat) {
                      state.enCatalog = enCat || {};
                  }).catch(function () { /* best-effort */ })
                : Promise.resolve();
            return fallbackReady.then(function () {
                if (revision !== state.loadRevision || state.lang !== resolved) return;
                hydrate(document);
                notify();
            });
        });
    }

    /**
     * Returns true if the live `status.locale` from the server should
     * override the locally-chosen language. In-app WebView: yes (app is
     * the source of truth). External tunnel/browser: no (web picker is
     * the source of truth). Exposed via the public API so core.js's
     * /status handler can decide whether to call setLang().
     */
    function shouldFollowServerLocale(serverLang) {
        if (!inAppWebView()) return false;
        // The Android app is authoritative in the embedded WebView. A daemon
        // that has just restarted can briefly report its old persisted locale
        // while an app-private pending write is being replayed. On a mismatch,
        // keep the app locale instead of flashing/reverting to that stale value.
        try {
            if (serverLang
                    && typeof window.AndroidBridge.getAppLocale === 'function') {
                var appLang = window.AndroidBridge.getAppLocale();
                if (appLang
                        && resolveLang(appLang) !== resolveLang(serverLang)) {
                    return false;
                }
            }
        } catch (e) { /* fall back to the established in-app behavior */ }
        return true;
    }

    /**
     * Bootstrap. Pick order depends on context:
     *   In-app WebView  — AndroidBridge.getAppLocale() (sync, always fresh)
     *                     → localStorage → navigator.language → 'en'
     *   External        — localStorage → navigator.language → 'en'
     *                     and asynchronously sync from /api/settings/appearance
     *                     so a freshly-rotated tunnel URL still serves the
     *                     user's last-picked language (localStorage is per
     *                     origin, the server-stored value survives URL flips).
     */
    function init() {
        if (state.loadingPromise) return state.loadingPromise;
        var picked = null;
        if (inAppWebView()) {
            try {
                if (typeof window.AndroidBridge.getAppLocale === 'function') {
                    var fromApp = window.AndroidBridge.getAppLocale();
                    if (fromApp) {
                        picked = fromApp;
                        // The app's locale is the source of truth in-app.
                        // Mirror it into localStorage so a stale value left
                        // there from before this code shipped (or from a
                        // prior tunnel session on the same WebView profile)
                        // can never resurface in a future load. Without
                        // this, a user who picked French on the tunnel,
                        // then English in the app, would still see French
                        // until they cleared cache.
                        try { setStored(resolveLang(fromApp)); } catch (e) {}
                    }
                }
            } catch (e) { /* fall through to localStorage */ }
        }
        if (!picked) picked = getStored() || detectFromBrowser();
        var initialLang = resolveLang(picked);
        state.lang = initialLang;
        noteActiveLang(initialLang);
        var revision = ++state.loadRevision;
        state.loadingPromise = fetchCatalog(initialLang).then(function (cat) {
            if (revision !== state.loadRevision || state.lang !== initialLang) return cat;
            state.catalog = cat || {};
            state.loaded = true;
            // Load en as a side-channel fallback when the active locale is non-en.
            // AWAITED, not fire-and-forget: callers gate their whole UI build on
            // init() (see key-mapping.html / automations.html), and dropdown
            // <option> text is written imperatively via textContent — it carries no
            // [data-i18n] attribute, so the later hydrate() cannot repair it. If a
            // page built its selects before enCatalog landed, every key missing from
            // the active locale rendered as the RAW KEY forever ("keymap.act_bsd").
            // That is not hypothetical: web/i18n/ar.json has no keymap or automation
            // section at all (all 188 keymap options), and nb.json is missing 77.
            // Waiting costs one parallel fetch of an already-cached asset.
            var fallbackReady = (initialLang !== 'en' && state.enCatalog == null)
                ? fetchCatalog('en').then(function (enCat) {
                      state.enCatalog = enCat || {};
                  }).catch(function () { /* best-effort — active catalog still usable */ })
                : Promise.resolve();
            return fallbackReady.then(function () {
                if (revision !== state.loadRevision || state.lang !== initialLang) return cat;
                hydrate(document);
                notify();
                // External mode: pull the server-stored web locale to handle
                // the tunnel-URL-rotation case (localStorage on the new
                // origin is empty, but the server remembers the last pick).
                // Skipped in-app — the AndroidBridge sync read above is
                // already authoritative. Stays fire-and-forget: it only
                // CORRECTS an already-rendered page, so gating init() on it
                // would delay first paint for every tunnel user.
                if (!inAppWebView()) {
                    fetchServerWebLocale().then(function (serverLang) {
                        if (!serverLang) return;
                        var resolved = resolveLang(serverLang);
                        if (resolved && resolved !== state.lang) {
                            // setLang() mirrors into localStorage, refetches,
                            // and race-guards publication. Skip persistence
                            // because this value was just read from the server.
                            setLang(resolved, { persist: false });
                        }
                    });
                }
                return cat;
            });
        });
        return state.loadingPromise;
    }

    /** Read the web-only locale from /api/settings/appearance. Returns null
     *  on any failure or if the server has the "auto" sentinel (which means
     *  "no explicit pick — use the local detection"). */
    function fetchServerWebLocale() {
        try {
            return fetch('/api/settings/appearance', { credentials: 'same-origin' })
                .then(function (r) { return r.ok ? r.json() : null; })
                .then(function (j) {
                    if (!j || !j.locale || j.locale === 'auto') return null;
                    return j.locale;
                })
                .catch(function () { return null; });
        } catch (e) {
            return Promise.resolve(null);
        }
    }

    /**
     * Translate the page as soon as core.js runs, before first paint, when the
     * catalog is available synchronously (in-app bundle or localStorage cache).
     * Pages still call init() later; it reuses an APK catalog or refreshes a
     * browser cache, then re-hydrates so stale data cannot survive first paint.
     */
    (function earlyHydrate() {
        try {
            // Stop theme.js's parse-time observer at DOMContentLoaded whatever happens below;
            // left running it would revert script writes to [data-i18n] nodes for the page's life.
            var early = window.__odI18nEarly;
            if (early) {
                var stopEarly = function () { early.stop(); };
                if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', stopEarly);
                else stopEarly();
            }
            var picked = null;
            try {
                if (inAppWebView() && typeof window.AndroidBridge.getAppLocale === 'function') {
                    picked = window.AndroidBridge.getAppLocale();
                }
            } catch (e) {}
            var lang = resolveLang(picked || getStored() || detectFromBrowser());
            if (lang === DEFAULT_LANG) return;
            var cat;
            if (early && early.lang === lang && early.catalog) {
                cat = early.catalog;
                // Older theme.js has no provenance marker: safely refresh it.
                if (early.fromBundle === true && inAppWebView()) {
                    earlyBundle = { lang: lang, catalog: cat };
                }
            } else {
                cat = bundledCatalog(lang);
                if (cat) earlyBundle = { lang: lang, catalog: cat };
                else cat = readCachedCatalog(lang);
            }
            if (!cat) return;
            state.lang = lang;
            state.catalog = cat;
            // English fallback from the app bundle only: a cached copy would make init() skip the
            // fresh English fetch, and keys added since would render as raw key names.
            state.enCatalog = bundledCatalog(DEFAULT_LANG);
            var earlyPass = function () {
                // Once init() has started it owns hydration; another pass would overwrite text
                // that page scripts wrote in between.
                if (state.loadingPromise) return;
                state.loaded = true;
                hydrate(document);
                // Without the English fallback (browser), t() would hand page scripts raw key
                // names for untranslated keys, so it keeps answering null until init() is done.
                if (!state.enCatalog) state.loaded = false;
            };
            earlyPass();
            if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', earlyPass);
        } catch (e) { /* init() still translates the page */ }
    })();

    return {
        init: init,
        t: t,
        plural: plural,
        hydrate: hydrate,
        setLang: setLang,
        onChange: onChange,
        getLang: function () { return state.lang; },
        modelName: modelName,
        getDisplayName: function (lang) { return DISPLAY_NAMES[lang] || lang; },
        supported: function () { return SUPPORTED.slice(); },
        // True when the app's server-side locale should override the local
        // pick — i.e. inside the Android WebView. The /status poll uses
        // this to avoid clobbering a tunnel user's web-only choice.
        shouldFollowServerLocale: shouldFollowServerLocale,
        // For tests / picker UI
        _resolve: resolveLang
    };
})();

/**
 * Unit formatting utility. All backend values are stored in km/km·h.
 * When the user's vehicle is set to miles, this module converts for display.
 * The mode is updated from the /status response on every poll cycle.
 */
BYD.units = {
    mode: 'km',  // 'km' or 'mi' — updated from /status.distanceUnit
    KM_TO_MI: 0.621371,

    /**
     * Format a distance value (stored in km) for display.
     *
     * `decimals` is honoured in BOTH unit modes. It previously applied only to km
     * and miles always rounded to whole, which silently discarded the precision
     * at call sites that ask for it — e.g. two odometer readings a few hundred
     * metres apart rendered as the same number.
     */
    dist(km, decimals) {
        if (km == null || isNaN(km)) return '--';
        if (this.mode === 'mi') {
            var mi = km * this.KM_TO_MI;
            return (decimals != null ? this.num(mi, decimals) : Math.round(mi)) + ' mi';
        }
        return (decimals != null ? this.num(km, decimals) : Math.round(km)) + ' km';
    },

    /** Format a speed value (stored in km/h) for display. */
    speed(kmh, decimals) {
        if (kmh == null || isNaN(kmh)) return '--';
        var d = decimals != null ? decimals : 1;
        if (this.mode === 'mi') return this.num(kmh * this.KM_TO_MI, d) + ' mph';
        return this.num(kmh, d) + ' km/h';
    },

    /** Return just the distance unit label. */
    distLabel() { return this.mode === 'mi' ? 'mi' : 'km'; },

    /** Return just the speed unit label. */
    speedLabel() { return this.mode === 'mi' ? 'mph' : 'km/h'; },

    /** Number with fixed decimals in the app language ("12,3" in French), without grouping. */
    num(value, decimals) {
        var v = Number(value), d = decimals || 0;
        try {
            return v.toLocaleString(BYD.i18n.getLang(),
                { minimumFractionDigits: d, maximumFractionDigits: d, useGrouping: false });
        } catch (e) {
            return v.toFixed(d);
        }
    },

    /** Size with a storage.unit_* unit ("12,3 Mo" in French); unit is B, KB, MB, GB or TB. */
    size(value, unit, decimals) {
        var n = this.num(value, decimals), key = 'storage.unit_' + unit.toLowerCase(), v = null;
        try { v = BYD.i18n.t(key, { n: n }); } catch (e) { /* English below */ }
        return v && v !== key ? v : n + ' ' + unit;
    },

    /** Amount with the currency symbol where the app language puts it ("€3.45", "3,45 €"). */
    money(value, sym, decimals) {
        var n = this.num(value, decimals != null ? decimals : 2), s = sym == null ? '' : String(sym), v = null;
        try { v = BYD.i18n.t('common.money_amount', { sym: s, n: n }); } catch (e) { /* English below */ }
        // Some symbols carry a trailing space ("CHF "), which an amount-first order leaves at the end.
        return (v && v !== 'common.money_amount' ? v : s + n).trim();
    },

    _timeLocaleHe() {
        var lang = '';
        try {
            if (window.BYD && BYD.i18n && typeof BYD.i18n.getLang === 'function') {
                lang = BYD.i18n.getLang() || '';
            }
        } catch (e) {}
        if (!lang) {
            try { lang = localStorage.getItem('overdrive_locale') || ''; } catch (e2) {}
        }
        if (!lang && typeof navigator !== 'undefined' && navigator.language) lang = navigator.language;
        var base = String(lang).toLowerCase().split('-')[0];
        return base === 'iw' || base === 'he';
    },

    _timeLabel(key, en, he) {
        try {
            if (window.BYD && BYD.i18n && typeof BYD.i18n.t === 'function') {
                var v = BYD.i18n.t(key);
                if (v && v !== key) return v;
            }
        } catch (e) {}
        return this._timeLocaleHe() ? he : en;
    },

    /**
     * Minute unit. compact=false is the word ("min" / "דקות");
     * compact=true is the short mark next to a number ("m" / "דק׳").
     * Meters stay "m" — this is only for durations.
     */
    minuteLabel(compact) {
        return this._timeLabel(
            compact ? 'vehicle.minute_compact' : 'vehicle.minute',
            compact ? 'm' : 'min',
            compact ? 'דק׳' : 'דקות');
    },

    /** Short hour mark ("h" / "שע׳"). */
    hourLabel() {
        return this._timeLabel('vehicle.hour_compact', 'h', 'שע׳');
    },

    /** Short second mark ("s" / "שנ׳"). */
    secondLabel() {
        return this._timeLabel('vehicle.second_compact', 's', 'שנ׳');
    },

    /** Leading space, except the glued English form "15m" / "3h" / "12s". */
    _timeSuffix(label, gluedAscii) {
        if (gluedAscii && label === gluedAscii) return label;
        return ' ' + label;
    },

    minuteSuffix(compact, glued) {
        return this._timeSuffix(this.minuteLabel(compact), glued ? 'm' : null);
    },

    hourSuffix(glued) {
        return this._timeSuffix(this.hourLabel(), glued ? 'h' : null);
    },

    secondSuffix(glued) {
        return this._timeSuffix(this.secondLabel(), glued ? 's' : null);
    },

    /** Convert km value to display value (number only, no label). */
    distVal(km) {
        if (km == null || isNaN(km)) return 0;
        return this.mode === 'mi' ? Math.round(km * this.KM_TO_MI) : Math.round(km);
    },

    /** Convert km/h value to display value (number only, no label). */
    speedVal(kmh) {
        if (kmh == null || isNaN(kmh)) return 0;
        return this.mode === 'mi' ? kmh * this.KM_TO_MI : kmh;
    },

    /**
     * Convert a "per-100km" rate (kWh/100km, %/100km, anything-per-100km)
     * to "per-100mi". Same rate over a longer distance unit, so the
     * numerator scales by 1/KM_TO_MI ≈ 1.609.
     */
    per100Val(perKm) {
        if (perKm == null || isNaN(perKm)) return 0;
        return this.mode === 'mi' ? perKm / this.KM_TO_MI : perKm;
    },

    /** Per-100 consumption label: "kWh/100km" or "kWh/100mi". */
    consumptionLabel() { return this.mode === 'mi' ? 'kWh/100mi' : 'kWh/100km'; },

    /**
     * Convert a "distance-per-kWh" efficiency (km/kWh) to the user's unit.
     * This is the inverse-facing sibling of per100Val: higher is better.
     * In miles mode, mi/kWh = km/kWh × KM_TO_MI (distance shrinks per unit).
     */
    effVal(kmPerKwh) {
        if (kmPerKwh == null || isNaN(kmPerKwh)) return 0;
        return this.mode === 'mi' ? kmPerKwh * this.KM_TO_MI : kmPerKwh;
    },

    /** Distance-per-energy efficiency label: "km/kWh" or "mi/kWh". */
    efficiencyLabel() { return this.mode === 'mi' ? 'mi/kWh' : 'km/kWh'; },

    /** "per km" or "per mi" for cost display. */
    perDistLabel() { return this.mode === 'mi' ? '/mi' : '/km'; },

    /** "%/km" or "%/mi" for SoC-based efficiency. */
    socPerDistLabel() { return this.mode === 'mi' ? ' %/mi' : ' %/km'; },

    /** Round a km/h threshold (40, 80) to the user's unit for legend labels. */
    speedThreshold(kmh) {
        return this.mode === 'mi' ? Math.round(kmh * this.KM_TO_MI) : kmh;
    },

    // ── Tyre pressure ────────────────────────────────────────────────
    // Canonical unit is kPa everywhere on the wire and in every threshold
    // comparison (see TyreLimitsApiHandler); these helpers convert at the
    // last render step only. pressureMode mirrors /status.pressureUnit the
    // same way `mode` mirrors distanceUnit. Default 'psi' matches what the
    // UI displayed before the preference existed.
    pressureMode: 'psi',  // 'kpa' | 'psi' | 'bar' — updated from /status.pressureUnit
    KPA_TO_PSI: 0.1450377,

    /**
     * Convert a kPa reading to the display value (number string in the app language, no label).
     * Decimals per unit: kPa integer (TPMS step ≈ 3 kPa), PSI one decimal
     * (matches the server's psi field rounding), bar two decimals.
     */
    pressureVal(kPa) {
        if (kPa == null || isNaN(kPa)) return '--';
        if (this.pressureMode === 'kpa') return String(Math.round(kPa));
        if (this.pressureMode === 'bar') return this.num(kPa / 100, 2);
        return this.num(kPa * this.KPA_TO_PSI, 1);
    },

    /** Format a kPa reading with its unit label, e.g. "36.5 PSI". */
    pressure(kPa) {
        if (kPa == null || isNaN(kPa)) return '--';
        return this.pressureVal(kPa) + ' ' + this.pressureLabel();
    },

    /** Return just the pressure unit label. */
    pressureLabel() {
        if (this.pressureMode === 'kpa') return 'kPa';
        if (this.pressureMode === 'bar') return 'bar';
        return 'PSI';
    }
};

/**
 * Clock times follow the head unit's 12/24-hour switch (/status.clock24h).
 * Until the head unit has one set, times keep the page language's default.
 */
BYD.clock = (function () {
    var KEY = 'overdrive_clock_24h';
    var h24 = null;
    try {
        var saved = localStorage.getItem(KEY);
        h24 = saved === '24' ? true : (saved === '12' ? false : null);
    } catch (e) { /* private mode */ }

    function pad(n) { return (n < 10 ? '0' : '') + n; }

    /** Intl options with the head unit's hour12 added once it is known. */
    function options(base) {
        var opts = {};
        for (var k in base) opts[k] = base[k];
        if (h24 !== null) opts.hour12 = !h24;
        return opts;
    }

    return {
        is24h: function () { return h24; },

        set: function (value) {
            var next = (value === true || value === false) ? value : null;
            if (next === h24) return;
            h24 = next;
            try {
                if (next === null) localStorage.removeItem(KEY);
                else localStorage.setItem(KEY, next ? '24' : '12');
            } catch (e) { /* private mode */ }
            try {
                window.dispatchEvent(new CustomEvent('byd:clock-changed', { detail: { h24: next } }));
            } catch (e) { /* CustomEvent unsupported */ }
        },

        options: options,

        /** Time of day for a Date or epoch ms, e.g. "19:25" or "07:25 PM". */
        time: function (value, lang, base) {
            var d = value instanceof Date ? value : new Date(value);
            if (isNaN(d.getTime())) return '';
            // Built by hand: some engines print "24:05" for hour12:false.
            if (h24 === true) return pad(d.getHours()) + ':' + pad(d.getMinutes());
            return d.toLocaleTimeString(lang, options(base || { hour: '2-digit', minute: '2-digit' }));
        }
    };
})();

/**
 * Screenshot privacy mode.
 *
 * The native Settings switch is persisted in unified config and echoed by
 * /status. This shared client applies the same policy to every daemon-served
 * page without copying masking rules into individual screens. The class is a
 * visual-only aid: values remain untouched for controls, links, and APIs.
 */
BYD.screenshotPrivacy = (function () {
    var MASK_CLASS = 'screenshot-privacy-mask';
    var AUTO_ATTR = 'data-screenshot-privacy-auto';
    var STYLE_ID = 'screenshotPrivacyStyle';
    var enabled = false;
    var observer = null;
    var scanQueued = false;
    var ipv4 = /(^|[^\d])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?::\d{1,5})?(?!\d)/;
    // Charging history renders stored coordinates to three decimal places,
    // while other screens retain the full precision. Treat both as location
    // data so a presentation-oriented rounding step cannot bypass the mask.
    var coordinates = /(^|[^\d.])[+-]?(?:\d{1,2}|1[0-7]\d|180)\.\d{3,}\s*[,;\/]\s*[+-]?(?:\d{1,2}|1[0-7]\d|180)\.\d{3,}(?![\d.])/;
    var labelledCoordinate = /\b(?:lat(?:itude)?|lon(?:gitude)?|lng)\s*[:=]\s*[+-]?\d{1,3}\.\d{3,}/i;
    var url = /\b(?:https?|wss?):\/\/\S+/i;
    var email = /\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b/i;
    var identityTokens = [
        'qrcode', 'deviceid', 'currenturl', 'tunnelurl', 'remoteurl',
        'ipaddress', 'latitude', 'longitude', 'coordinates', 'location',
        'address', 'mapcontainer', 'dashlocation', 'detailloc', 'locrow',
        'placefilter', 'placesearch', 'thumbnail', 'videoplayer',
        'camerapreview', 'cameraimage', 'snapshot', 'platenumber',
        'licenseplate'
    ];

    function ensureStyle() {
        if (document.getElementById(STYLE_ID)) return;
        var style = document.createElement('style');
        style.id = STYLE_ID;
        style.textContent =
            'html.screenshot-privacy-mode .' + MASK_CLASS + ' {' +
            'filter: blur(14px) brightness(.42) contrast(.45) saturate(.25) !important;' +
            '-webkit-filter: blur(14px) brightness(.42) contrast(.45) saturate(.25) !important;' +
            'user-select: none !important;' +
            '-webkit-user-select: none !important;' +
            '}' +
            'html.screenshot-privacy-mode img.' + MASK_CLASS + ',' +
            'html.screenshot-privacy-mode video.' + MASK_CLASS + ',' +
            'html.screenshot-privacy-mode canvas.' + MASK_CLASS + ',' +
            'html.screenshot-privacy-mode .recording-thumbnail.' + MASK_CLASS + ',' +
            'html.screenshot-privacy-mode .video-player.' + MASK_CLASS + ' {' +
            'filter: blur(22px) brightness(.32) contrast(.35) saturate(.15) !important;' +
            '-webkit-filter: blur(22px) brightness(.32) contrast(.35) saturate(.15) !important;' +
            '}';
        (document.head || document.documentElement).appendChild(style);
    }

    function normalize(value) {
        return String(value || '').toLowerCase().replace(/[^a-z0-9]/g, '');
    }

    function hasSensitiveIdentity(el) {
        if (!el || !el.getAttribute) return false;
        if (el.hasAttribute('data-screenshot-private')) return true;
        var identity = normalize(
            (el.id || '') + ' ' +
            (typeof el.className === 'string' ? el.className : '') + ' ' +
            (el.getAttribute('name') || '') + ' ' +
            (el.getAttribute('aria-label') || '') + ' ' +
            (el.getAttribute('data-card-id') || '') + ' ' +
            (el.getAttribute('data-filter-row') || '')
        );
        if (identity.indexOf('qr') >= 0) return true;
        for (var i = 0; i < identityTokens.length; i++) {
            if (identity.indexOf(identityTokens[i]) >= 0) return true;
        }
        return false;
    }

    function directText(el) {
        if (!el) return '';
        var tag = String(el.tagName || '').toLowerCase();
        if (tag === 'input' || tag === 'textarea') return el.value || '';
        var result = '';
        for (var i = 0; i < el.childNodes.length; i++) {
            var node = el.childNodes[i];
            if (node.nodeType === 3) result += ' ' + node.nodeValue;
        }
        return result;
    }

    function hasSensitiveText(text) {
        var value = String(text || '').trim();
        return value && (ipv4.test(value) || coordinates.test(value) ||
            labelledCoordinate.test(value) || url.test(value) || email.test(value));
    }

    function mark(el) {
        if (!el || !el.classList || el === document.body || el === document.documentElement) return;
        var ancestor = el.parentElement && el.parentElement.closest
            ? el.parentElement.closest('.' + MASK_CLASS)
            : null;
        if (ancestor) return;
        el.classList.add(MASK_CLASS);
        el.setAttribute(AUTO_ATTR, 'true');
    }

    function scan(root) {
        if (!enabled || !document.documentElement) return;
        ensureStyle();
        var scope = root && root.nodeType === 1 ? root : document;
        var elements = [];
        if (scope.nodeType === 1) elements.push(scope);
        var descendants = scope.querySelectorAll ? scope.querySelectorAll('*') : [];
        for (var i = 0; i < descendants.length; i++) elements.push(descendants[i]);

        for (var j = 0; j < elements.length; j++) {
            var el = elements[j];
            var tag = String(el.tagName || '').toLowerCase();
            if (tag === 'script' || tag === 'style' || tag === 'link' || tag === 'meta') continue;
            if (hasSensitiveIdentity(el) || hasSensitiveText(directText(el))) mark(el);
        }
    }

    function queueScan() {
        if (scanQueued || !enabled) return;
        scanQueued = true;
        setTimeout(function () {
            scanQueued = false;
            scan(document);
        }, 0);
    }

    function setEnabled(next) {
        next = !!next;
        if (enabled === next) {
            if (enabled) queueScan();
            return;
        }
        enabled = next;
        if (!document.documentElement) return;
        document.documentElement.classList.toggle('screenshot-privacy-mode', enabled);
        if (enabled) {
            ensureStyle();
            scan(document);
            if (!observer && typeof MutationObserver !== 'undefined') {
                observer = new MutationObserver(queueScan);
                observer.observe(document.documentElement, {
                    childList: true,
                    subtree: true,
                    characterData: true
                });
            }
        } else {
            if (observer) observer.disconnect();
            observer = null;
            scanQueued = false;
            var marked = document.querySelectorAll('[' + AUTO_ATTR + ']');
            for (var i = 0; i < marked.length; i++) {
                marked[i].classList.remove(MASK_CLASS);
                marked[i].removeAttribute(AUTO_ATTR);
            }
        }
    }

    return {
        setEnabled: setEnabled,
        isEnabled: function () { return enabled; },
        scan: scan
    };
})();

/**
 * Offline copy notice. When the car can't be reached, the phone's service worker serves its
 * saved copy: replies carry X-OverDrive-Offline, pages an od-offline-shell meta tag.
 */
BYD.offline = (function () {
    var DAY_MS = 86400000;
    var RELOAD_KEY = 'od_offline_shell_reload';
    var AUTO_RELOAD_KEY = 'od_offline_auto_reload';
    var EDGE_RELOAD_KEY = 'od_offline_edge_reload';
    var DIALOGS = '[aria-modal="true"],[role="dialog"],[role="alertdialog"],dialog[open],.modal-backdrop';
    var INPUT_QUIET_MS = 5000;
    // Pages with Apply/Save turn these on while edits are staged.
    var PENDING = '.unsaved-indicator,.has-changes';
    // Last pointer, touch, key, click, input or change event from the user.
    var lastInput = 0;
    // Touched since load (a click, key, input or change): it may hold unsaved edits, so no automatic reload.
    var dirty = false;
    // This page asked for a reload; the automatic one is not tried again.
    var reloadAsked = false;
    // While a reload is on its way, page handlers miss all of these; HELD ones also lose their default action.
    // STOPPED ones keep it (passive listeners), so drags still scroll; a native slider moves but its input/change are stopped.
    var HELD = ['pointerup', 'mouseup', 'touchend', 'click', 'keydown', 'submit'];
    var STOPPED = ['pointerdown', 'mousedown', 'pointermove', 'mousemove', 'touchstart', 'touchmove', 'input', 'change'];
    var HOLD_OPTS = { capture: true, passive: false };
    var STOP_OPTS = { capture: true, passive: true };
    var releaseTimer = null;
    // Modifier keys and shortcuts aren't edits.
    var MODIFIER = /^(Shift|Control|Alt|Meta|OS|CapsLock|Fn|AltGraph)$/;
    // A live /status showed another app version than this offline shell.
    var staleShell = false;
    var active = false;
    // The car answers again but the page still shows copied content: the banner offers a reload.
    var back = false;
    var cachedAt = null;
    var dataFromCopy = false;
    var shellSeen = false;
    // App version of an offline shell page; null once a live /status has settled it.
    var shellVersion = null;
    // 'connecting' (the service worker hasn't heard from the car yet) or 'offline' while the banner shows.
    // Connecting turns offline after 10 s. Within one outage offline turns back to connecting only on od-link-up.
    var link = null;
    var connectTimer = null;
    var CONNECTING_MS = 10000;
    // A same-origin GET other than /status failed on this page (auth.js calls noteLoadFailed()).
    var loadFailed = false;
    // Copied or failed data that no onReconnect handler refreshes: reload once that's safe.
    var wantReload = false;
    var reconnectHandlers = [];

    function tr(key, vars, fallback) {
        var v = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key, vars) : null;
        if (v && v !== key) return v;
        for (var name in vars) fallback = fallback.split('{' + name + '}').join(vars[name]);
        return fallback;
    }

    function when(ms) {
        var d = new Date(ms);
        var lang = BYD.i18n.getLang();
        // Same format as the sidebar clock (startClock).
        var time = BYD.clock.time(d, lang, { hour: '2-digit', minute: '2-digit', hour12: false });
        if (d.toDateString() === new Date().toDateString()) return time;
        return d.toLocaleDateString(lang, { month: 'short', day: 'numeric' }) + ' ' + time;
    }

    function text() {
        var age = cachedAt ? Date.now() - cachedAt : 0;
        if (link === 'connecting') {
            return tr('offline.connecting', { time: cachedAt ? when(cachedAt) : '--' },
                'Connecting to the car · showing data from {time}');
        }
        if (age > 3 * DAY_MS) {
            return tr('offline.banner_old', { days: Math.floor(age / DAY_MS) },
                "Can't reach the car through this link · showing data from {days} days ago. " +
                'If you changed or reset the tunnel, this link may no longer work.');
        }
        return tr('offline.banner', { time: cachedAt ? when(cachedAt) : '--' },
            "Can't reach the car through this link · showing data from {time}");
    }

    function inBanner(t) {
        for (var n = t; n && n.nodeType === 1; n = n.parentNode) {
            if (n.id === 'odOfflineBanner') return true;
        }
        return false;
    }

    // Window capture runs before any page handler, whatever the page's CSS (e.g. a dock with pointer-events:auto).
    function holdInput(e) {
        if (inBanner(e.target)) return;
        e.stopImmediatePropagation();
        if (HELD.indexOf(e.type) >= 0) e.preventDefault();
    }

    function hold(on) {
        var method = on ? 'addEventListener' : 'removeEventListener';
        HELD.forEach(function (type) { window[method](type, holdInput, HOLD_OPTS); });
        STOPPED.forEach(function (type) { window[method](type, holdInput, STOP_OPTS); });
    }

    /** Reloads. Until the new page commits (at most 20 s), only the banner takes taps and keys. */
    function reloadNow() {
        if (releaseTimer === null) hold(true);
        else clearTimeout(releaseTimer);
        releaseTimer = setTimeout(function () {
            releaseTimer = null;
            hold(false);
        }, 20000);
        window.location.reload();
    }

    function render() {
        if ((!active && !back) || !document.body) return;
        var el = document.getElementById('odOfflineBanner');
        if (!el) {
            el = document.createElement('div');
            el.id = 'odOfflineBanner';
            el.setAttribute('aria-live', 'polite');
            // A card clear of the top edge, where iOS blurs content. top:8px stays where env() is unsupported.
            el.style.cssText = 'position:fixed;top:8px;top:calc(env(safe-area-inset-top, 0px) + 8px);' +
                'left:10px;right:10px;margin:0 auto;max-width:560px;z-index:40000;' +
                'padding:7px 12px;border-radius:10px;box-shadow:0 4px 14px rgba(0,0,0,.28);' +
                'color:#1c1917;font-size:13px;font-weight:600;line-height:1.35;text-align:center;' +
                '-webkit-text-size-adjust:100%;';
            el.addEventListener('click', function () { if (back) reloadNow(); });
            el.addEventListener('keydown', function (e) {
                if (!back || !(e.key === 'Enter' || e.key === ' ' || e.keyCode === 13 || e.keyCode === 32)) return;
                e.preventDefault();
                reloadNow();
            });
            document.body.appendChild(el);
        }
        var role = back ? 'button' : 'status';
        if (el.getAttribute('role') !== role) {
            el.setAttribute('role', role);
            if (back) el.setAttribute('tabindex', '0');
            else el.removeAttribute('tabindex');
            // The amber/connecting card lets taps through to the header under it (menu, back) while saved pages show.
            el.style.pointerEvents = back ? 'auto' : 'none';
            el.style.cursor = back ? 'pointer' : '';
        }
        el.style.background = back ? '#6ee7b7' : link === 'connecting' ? '#e2e8f0' : '#fbbf24';
        var value = back ? tr('offline.back_online', null, 'Connected again. Tap to refresh.') : text();
        if (el.textContent !== value) el.textContent = value;
    }

    function emit(name, detail) {
        try {
            window.dispatchEvent(new CustomEvent(name, { detail: detail }));
        } catch (e) { /* CustomEvent unsupported */ }
    }

    function setLink(next) {
        if (next !== 'connecting') {
            link = 'offline';
            clearTimeout(connectTimer);
            connectTimer = null;
        } else if (!link) {
            link = 'connecting';
            connectTimer = setTimeout(function () {
                connectTimer = null;
                if (active && link === 'connecting') { link = 'offline'; render(); }
            }, CONNECTING_MS);
        }
    }

    /** opts.data: non-/status data on this page came from the copy. opts.link: 'unknown' (connecting) or 'down' (default). */
    function show(ms, opts) {
        var at = Number(ms);
        // The banner names the oldest copy on the page.
        if (isFinite(at) && at > 0) cachedAt = cachedAt ? Math.min(cachedAt, at) : at;
        if (opts && opts.data === true) dataFromCopy = true;
        var wasActive = active;
        active = true;
        back = false;
        setLink(opts && opts.link === 'unknown' ? 'connecting' : 'offline');
        document.documentElement.setAttribute('data-od-offline', '1');
        if (document.body) render();
        else document.addEventListener('DOMContentLoaded', render);
        if (!wasActive) emit('byd:offline', { cachedAt: cachedAt });
    }

    function hide() {
        if (!active && !back) return;
        var wasActive = active;
        active = false;
        back = false;
        link = null;
        clearTimeout(connectTimer);
        connectTimer = null;
        wantReload = false;
        cachedAt = null;
        dataFromCopy = false;
        document.documentElement.removeAttribute('data-od-offline');
        var el = document.getElementById('odOfflineBanner');
        if (el && el.parentNode) el.parentNode.removeChild(el);
        if (wasActive) emit('byd:online', null);
    }

    /** Laid out, not visibility:hidden, no ancestor at opacity 0 (some closed overlays stay mounted, faded out). */
    function shown(el) {
        if (!el.getClientRects().length) return false;
        if (!window.getComputedStyle) return true;
        if (window.getComputedStyle(el).visibility === 'hidden') return false;
        for (var n = el; n && n.nodeType === 1; n = n.parentNode) {
            if (parseFloat(window.getComputedStyle(n).opacity) === 0) return false;
        }
        return true;
    }

    /** A .has-changes control, or an .unsaved-indicator switched on. display isn't inherited, so a marker
     *  on an inactive tab still reads as on; Apply/Save switching them off makes the page safe again. */
    function editsPending() {
        var marks = document.querySelectorAll(PENDING);
        for (var i = 0; i < marks.length; i++) {
            if (marks[i].classList.contains('has-changes')) return true;
            var cs = window.getComputedStyle ? window.getComputedStyle(marks[i]) : null;
            if (cs ? cs.display !== 'none' : marks[i].classList.contains('show')) return true;
        }
        return false;
    }

    /** A BYD module (one level down, e.g. BYD.surveillance) reports edits staged on any of its tabs. */
    function moduleUnsaved() {
        var mods = window.BYD || {};
        var keys = Object.keys(mods);
        for (var i = 0; i < keys.length; i++) {
            try {
                var m = mods[keys[i]];
                if (m !== null && typeof m === 'object' && m.hasUnsavedChanges === true) return true;
            } catch (e) { /* a getter that throws is skipped */ }
        }
        return false;
    }

    /** Visible page, nothing changed or staged, no unsettled write, no input for 5 s, no focused field, no open dialog. */
    function safeToReload() {
        try {
            if (document.hidden || dirty || editsPending()) return false;
            if (moduleUnsaved()) return false;
            // auth.js declares BYDAuth with const: a global binding, not a window property.
            if (typeof BYDAuth !== 'undefined' && BYDAuth && BYDAuth.pendingWrites > 0) return false;
            if (Date.now() - lastInput < INPUT_QUIET_MS) return false;
            var el = document.activeElement;
            if (el && (/^(INPUT|TEXTAREA|SELECT)$/.test(el.tagName) || el.isContentEditable)) return false;
            var open = document.querySelectorAll(DIALOGS);
            for (var i = 0; i < open.length; i++) {
                if (shown(open[i])) return false;
            }
            return true;
        } catch (e) { return false; }
    }

    /** True, and recorded, unless this tab already reloaded for key within ms. Storage errors: false. */
    function reloadAllowed(key, ms) {
        try {
            if (Date.now() - (Number(sessionStorage.getItem(key)) || 0) < ms) return false;
            sessionStorage.setItem(key, String(Date.now()));
        } catch (e) { return false; }
        return true;
    }

    /** A shell on an older app version reloads once that's safe; true when it asked. */
    function reloadShell(status) {
        var version = status && status.appVersion;
        if (shellVersion !== null && version) {
            staleShell = version !== shellVersion;
            shellVersion = null;
        }
        // At most one reload a minute per tab, so a shell that keeps coming back can't loop.
        if (!staleShell || reloadAsked || !safeToReload() || !reloadAllowed(RELOAD_KEY, 60000)) return false;
        reloadAsked = true;
        reloadNow();
        return true;
    }

    /** Live /status. The first one while the banner shows is the reconnect: the banner goes, byd:online fires and
     *  onReconnect handlers refresh the page in place. A reload follows only for a changed app version, or for
     *  copied or failed data when no handler is registered. */
    function onLiveStatus(status) {
        if (active) {
            var copied = dataFromCopy, at = cachedAt;
            hide();
            reconnectHandlers.slice().forEach(function (fn) {
                try { fn(); } catch (e) { /* one failing handler doesn't stop the others */ }
            });
            wantReload = !reconnectHandlers.length && (copied || loadFailed);
            // Without handlers the copy stays on screen until that reload.
            if (wantReload) { dataFromCopy = copied; cachedAt = at; }
        }
        // A handler that showed the banner again started a new outage; its own reconnect decides.
        if (active) return;
        // Both rules are checked again on every live reply until one asks for a reload.
        var askedBefore = reloadAsked;
        if (!reloadShell(status) && wantReload && !reloadAsked && safeToReload() && reloadAllowed(AUTO_RELOAD_KEY, 30000)) {
            reloadAsked = true;
            reloadNow();
        }
        // A wanted reload that has to wait, or an earlier one that left this page here, offers the green tap banner.
        if ((staleShell || wantReload) && !back && (askedBefore || !reloadAsked)) {
            back = true;
            render();
        }
    }

    function readShell() {
        var meta = shellSeen ? null : document.querySelector('meta[name="od-offline-shell"]');
        if (!meta) return;
        shellSeen = true;
        // "<cachedAt>|<appVersion>[|<link>]". The worker serves copied pages at once while the link is unknown,
        // so a copied page alone doesn't mean the car is down.
        var parts = (meta.getAttribute('content') || '').split('|');
        shellVersion = parts.length > 1 ? parts[1] : '';
        show(parts[0], { link: parts[2] === 'down' ? 'down' : 'unknown' });
    }

    if (BYD.i18n && BYD.i18n.onChange) BYD.i18n.onChange(render);
    readShell();
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', readShell);
    /** Any input or change may be an unsaved edit (some pages stage switches until Apply), except in the global search. */
    function unsavedEdit(e) {
        var el = e.target;
        return !(el && el.nodeType === 1 && el.closest && el.closest('.od-search-panel'));
    }
    /** A tap on the amber or connecting card's area, which falls through to the header under it. No coordinates: no. */
    function onAmberCard(e) {
        if (!active || typeof e.clientX !== 'number' || typeof e.clientY !== 'number') return false;
        var el = document.getElementById('odOfflineBanner');
        if (!el) return false;
        var r = el.getBoundingClientRect();
        return e.clientX >= r.left && e.clientX <= r.right && e.clientY >= r.top && e.clientY <= r.bottom;
    }

    /** A click, or a key that could edit, outside the banner. */
    function touches(e) {
        if (inBanner(e.target)) return false;
        if (e.type === 'click') return !onAmberCard(e);
        return e.type === 'keydown' && !MODIFIER.test(e.key || '') && !e.metaKey && !e.ctrlKey && !e.altKey;
    }
    // Capture phase: a handler that stops propagation can't hide the input. Script-made taps, clicks and keys
    // don't count; script-made input/change do (custom controls fire them from click handlers).
    var noteInput = function (e) {
        var value = e.type === 'input' || e.type === 'change';
        if (!value && e.isTrusted === false) return;
        lastInput = Date.now();
        if (value ? unsavedEdit(e) : touches(e)) dirty = true;
    };
    ['pointerdown', 'touchstart', 'keydown', 'click', 'input', 'change'].forEach(function (type) {
        document.addEventListener(type, noteInput, true);
    });

    return {
        show: show,
        hide: hide,
        isActive: function () { return active; },
        /** 'connecting', 'offline', or null when neither banner shows (also while the green one does). */
        linkState: function () { return active ? link : null; },
        /** fn() runs once per reconnect, after the banner is gone, to refresh the page's views in place. */
        onReconnect: function (fn) {
            if (typeof fn === 'function' && reconnectHandlers.indexOf(fn) < 0) reconnectHandlers.push(fn);
        },
        noteLoadFailed: function () { loadFailed = true; },
        /** od-link-up: the worker heard the car, so writes go out while the page's own poll comes back. A later
         *  copy tagged down makes the card amber again. */
        /** od-edge-page: the tunnel edge answers pages itself now (sign-in, share gone, login), and the link
         *  needs the user, so reload past the safety rules; at most once per 30 s per tab, never on http. */
        _edgePage: function () {
            // The sign-in page is already where the edge sends a refused session.
            if (/\/login\.html$/.test(window.location.pathname)) return;
            if (window.location.protocol === 'http:' || !reloadAllowed(EDGE_RELOAD_KEY, 30000)) return;
            reloadAsked = true;
            reloadNow();
        },
        _linkUp: function () {
            if (!active) return;
            clearTimeout(connectTimer);
            connectTimer = null;
            if (link === 'offline') {
                link = 'connecting';
                render();
            }
        },
        _onLiveStatus: onLiveStatus
    };
})();

BYD.core = {
    deviceId: null,
    pollInterval: null,
    tickInFlight: false,
    // Set by startStatusPolling.
    _pollNow: null,
    lastStatus: null,
    // True only when the latest /status reply was the phone's saved copy (X-OverDrive-Offline).
    lastPollWasCopy: false,
    // Counts /status fetch failures (network error, non-2xx, JSON parse).
    // Drives the UI "stale" / "disconnected" indicators and a sooner retry,
    // so a brief tunnel/Wi-Fi blip doesn't blank the dashboard for 5 s.
    pollFailureCount: 0,
    // Whether we've ever received a populated vehicle-data status. Used to
    // decide between "Waiting for vehicle…" (first load, binders not bound
    // yet) and last-known-good (we had data, transient error since).
    hasEverHadVehicleData: false,
    POLL_INTERVAL_OK_MS: 5000,
    POLL_INTERVAL_RETRY_MS: 1500,
    // Cadence while the tab is hidden/backgrounded. A tab left open over the
    // tunnel (e.g. a phone pointed at the zrok URL) would otherwise poll
    // /status every 5 s, 24/7 (~17k polls/day) over cellular. When nothing is
    // on screen there is nothing to refresh, so back off hard and resume
    // instantly on show (visibilitychange below forces an immediate tick).
    POLL_INTERVAL_HIDDEN_MS: 60000,
    POLL_STALE_AFTER_FAILURES: 2,
    // A request in flight when the link dropped can hang on a dead socket; bound it so the poll resumes.
    STATUS_FETCH_TIMEOUT_MS: 8000,
    // Without a saved copy the service worker sends the follow-up to the network; don't wait for it.
    STATUS_COPY_TIMEOUT_MS: 3000,

    /**
     * Initialize core module
     */
    init() {
        this.startStatusPolling();
        this.startClock();
        console.log('[Core] Initialized');
    },

    /**
     * Start clock update (if element exists)
     */
    startClock() {
        // The clock displays hours and minutes, so updating every second
        // causes 60x more DOM lookups and date formatting than necessary.
        if (this.clockStarted) { return; }
        this.clockStarted = true;
        const self = this;
        const update = () => {
            if (!document.hidden) {
                const el = document.getElementById('currentTime');
                if (el) {
                    const time = BYD.clock.is24h() !== null
                        ? BYD.clock.time(new Date(), BYD.i18n.getLang())
                        : new Date().toLocaleTimeString(BYD.i18n.getLang(), {
                            hour: '2-digit',
                            minute: '2-digit',
                            hour12: false
                        });
                    if (el.textContent !== time) { el.textContent = time; }
                }
            }
            // Align the next wakeup with the next minute boundary.
            self.clockTimer = setTimeout(update, 60000 - (Date.now() % 60000) + 20);
        };
        const refreshNow = () => {
            if (document.hidden) return;
            clearTimeout(self.clockTimer);
            update();
        };
        document.addEventListener('visibilitychange', refreshNow);
        // The 12/24 h switch and a language change no longer ride a 1 s tick.
        window.addEventListener('byd:clock-changed', refreshNow);
        if (BYD.i18n && BYD.i18n.onChange) BYD.i18n.onChange(refreshNow);
        update();
    },

    /**
     * Start status polling.
     *
     * Adaptive cadence: 5 s on success, 1.5 s while failing. Self-rescheduling
     * (no fixed setInterval) so the next tick always reflects the current
     * health — without this, a single long-fail period would still hold the
     * UI in "stale" for the full 5 s after recovery.
     */
    startStatusPolling() {
        var self = this;
        // An od-link-up during a tick queues one poll for the moment that tick ends.
        var pollAgain = false;
        function next(delay) {
            self.tickInFlight = false;
            if (pollAgain) {
                pollAgain = false;
                tick();
            } else {
                self.pollInterval = setTimeout(tick, delay);
            }
        }
        function tick() {
            // Single-flight guard: never run two self-rescheduling chains at
            // once. A visibilitychange firing mid-fetch must not spawn a
            // second loop (which would double the poll rate and leak a timer).
            if (self.tickInFlight) { return; }
            self.tickInFlight = true;
            self.pollInterval = null;  // no pending timer while fetching
            self.refreshStatus().then(function (ok) {
                var delay;
                if (typeof document !== 'undefined' && document.hidden) {
                    // Tab not visible — back off to the hidden cadence
                    // regardless of OK/retry to stop background cellular polling.
                    delay = self.POLL_INTERVAL_HIDDEN_MS;
                } else {
                    delay = ok ? self.POLL_INTERVAL_OK_MS : self.POLL_INTERVAL_RETRY_MS;
                }
                next(delay);
            }, function () {
                // refreshStatus() is async and could reject — clear the flag and
                // reschedule so a thrown error can never wedge polling forever.
                next(self.POLL_INTERVAL_RETRY_MS);
            });
        }
        // Resume immediately when the tab becomes visible again: cancel the
        // pending (possibly 60 s) hidden-cadence timer and tick now so the
        // dashboard is fresh the instant the user looks at it. tick() is a
        // no-op if a fetch is already in flight (guarded above).
        if (typeof document !== 'undefined' && document.addEventListener) {
            document.addEventListener('visibilitychange', function () {
                if (!document.hidden) {
                    if (self.pollInterval) { clearTimeout(self.pollInterval); self.pollInterval = null; }
                    tick();
                }
            });
        }
        // Network back, page restored from the back/forward cache or window refocused: poll now.
        if (typeof window !== 'undefined' && window.addEventListener) {
            var wake = function () {
                if (self.tickInFlight || (typeof document !== 'undefined' && document.hidden)) return;
                if (self.pollInterval) { clearTimeout(self.pollInterval); self.pollInterval = null; }
                tick();
            };
            window.addEventListener('online', wake);
            window.addEventListener('pageshow', wake);
            window.addEventListener('focus', wake);
        }
        // Service worker link-up (_onLinkUp): poll now, or right after the poll in flight (one queued at most).
        self._pollNow = function () {
            if (self.tickInFlight) {
                pollAgain = true;
                return;
            }
            if (self.pollInterval) { clearTimeout(self.pollInterval); self.pollInterval = null; }
            tick();
        };
        // The chain re-arms itself after every tick; restart it if it ever ends with nothing pending.
        setInterval(function () {
            if (!self.tickInFlight && !self.pollInterval
                    && !(typeof document !== 'undefined' && document.hidden)) {
                tick();
            }
        }, 15000);
        tick();
    },

    /**
     * Refresh status from server (consolidated — includes GPS, vehicle data, etc).
     *
     * Resilience contract:
     *   - On HTTP 401: redirect to /login.html (JWT expired or never set).
     *   - On network/parse error: keep previously-rendered values, increment
     *     failure counter, and let startStatusPolling() retry sooner. We do
     *     NOT reset cards to "--" on a single bad poll — that's what made
     *     the dashboard look broken on tunnel hiccups.
     *   - On success but vehicleDataReady=false: show "Waiting for vehicle…"
     *     in the EV card on first load; keep last-known after that.
     *
     * @returns {Promise<Object|null>} the parsed status object on success
     *          (truthy → OK, used by tick() and update-flow's drift watch),
     *          or null on failure.
     */
    async refreshStatus() {
        var abort = (typeof AbortController !== 'undefined') ? new AbortController() : null;
        var deadlineTimer = null;
        var timedOut = false;
        var timeoutMs = this.STATUS_FETCH_TIMEOUT_MS;
        // Chrome 58 (in-car WebView) has no AbortController: the race still releases the poll.
        var deadline = new Promise(function (resolve, reject) {
            deadlineTimer = setTimeout(function () {
                timedOut = true;
                if (abort) { try { abort.abort(); } catch (ignored) {} }
                reject(new Error('status request timed out'));
            }, timeoutMs);
        });
        deadline.catch(function () {});
        var recovered = this.pollFailureCount >= this.POLL_STALE_AFTER_FAILURES;
        try {
            let res = null;
            let status;
            try {
                res = await Promise.race([
                    abort ? fetch('/status', { signal: abort.signal }) : fetch('/status'),
                    deadline
                ]);
                if (res.ok) status = await Promise.race([res.json(), deadline]);
            } catch (e) {
                // Network error or our timeout (not an HTTP error or bad JSON): one try at the saved copy.
                const copy = (timedOut || !res) ? await this._statusCopy() : null;
                if (!copy) throw e;
                res = copy.res;
                status = copy.status;
            }
            // 401 means JWT is missing/expired/invalid — bounce to login so
            // the user lands on a screen that actually does something. The
            // global fetch wrapper in auth.js attaches Authorization but does
            // NOT redirect on 401; we handle it here for /status specifically.
            if (res.status === 401) {
                clearTimeout(deadlineTimer);
                this.lastPollWasCopy = false;
                this._showStaleBanner('disconnected');
                const path = window.location.pathname + window.location.search;
                window.location.href = '/login.html?redirect=' + encodeURIComponent(path);
                return null;
            }
            if (!res.ok) {
                throw new Error('HTTP ' + res.status);
            }
            clearTimeout(deadlineTimer);
            // Set by the phone's service worker on a reply it served from its saved copy.
            const offlineAt = res.headers ? res.headers.get('X-OverDrive-Offline') : null;
            const offline = offlineAt != null;
            this.lastPollWasCopy = offline;
            if (!offline) {
                this.pollFailureCount = 0;
                this._clearStaleBanner();
            }
            this.lastStatus = status;
            // Track whether the server has ever delivered real vehicle data.
            // Drives the "Waiting for vehicle…" placeholder vs. last-known
            // behaviour on cards downstream.
            const hadData = !!(status.soc || status.range || status.charging);
            if (hadData && !offline) this.hasEverHadVehicleData = true;

            // One persisted developer switch controls native and web captures.
            // Apply before updating fields so newly-written sensitive values
            // are masked during the same render turn.
            if (BYD.screenshotPrivacy) {
                BYD.screenshotPrivacy.setEnabled(!!status.screenshotPrivacyMode);
            }

            // Distance unit preference (from user setting / auto-detect).
            // Announce a real CHANGE: this poll runs at ~1 Hz and silently
            // swapped the mode, so every already-rendered value flipped to the
            // new unit while its label — written only when the page itself
            // handles a unit switch — kept saying the old one. Pages listen for
            // this and repaint; the guard means a steady-state poll fires nothing.
            if (status.distanceUnit) {
                var previousDistanceUnit = BYD.units.mode;
                BYD.units.mode = status.distanceUnit;
                if (previousDistanceUnit !== status.distanceUnit) {
                    try {
                        window.dispatchEvent(new CustomEvent('byd:units-changed', {
                            detail: { mode: status.distanceUnit }
                        }));
                    } catch (e) { /* CustomEvent unsupported — values still convert */ }
                }
            }

            // Tyre pressure display unit — same delivery pattern as
            // distanceUnit. Guarded to the known tokens so an older/newer
            // server can't push a value the formatters don't understand.
            if (status.pressureUnit === 'kpa' || status.pressureUnit === 'psi'
                    || status.pressureUnit === 'bar') {
                BYD.units.pressureMode = status.pressureUnit;
            }

            // Head unit 12/24-hour switch; absent means not read yet, so keep the saved one.
            if ('clock24h' in status) BYD.clock.set(status.clock24h);

            // Locale sync — ONLY in the Android WebView, where the app's
            // language picker is the source of truth. External tunnel /
            // browser users keep their own web-only locale; we must not
            // clobber their pick with the app's server-side LocaleManager
            // value (which is what status.locale carries).
            if (status.locale && BYD.i18n
                    && BYD.i18n.shouldFollowServerLocale
                    && status.locale !== BYD.i18n.getLang()
                    && BYD.i18n.shouldFollowServerLocale(status.locale)) {
                BYD.i18n.setLang(status.locale, { persist: false });
            }

            // Device ID
            if (status.deviceId) {
                this.deviceId = status.deviceId;
                const el = document.getElementById('deviceId');
                if (el) el.textContent = status.deviceId;
            }

            // App version. appVersion is getDisplayVersionFromFile() — the
            // VERSION_FILE-persisted installed GitHub label "<channel>-v<semver>"
            // (e.g. "braveheart-v27.4"), falling back to the BuildConfig identity
            // only when nothing was installed via the updater. Either way it
            // ALREADY carries its own "-v", so do NOT prepend another 'v' (that
            // produced "valpha-v26.0"). Show the label verbatim, matching the
            // native About row (also getDisplayVersion / VERSION_FILE-first).
            if (status.appVersion) {
                const el = document.getElementById('appVersion');
                if (el) el.textContent = status.appVersion;
            }

            // 12V Battery
            if (status.battery) {
                const el = document.getElementById('batteryValue');
                const voltage = Number(status.battery.voltage);
                const voltageFresh = status.battery.available !== false
                    && status.battery.isStale !== true
                    && isFinite(voltage)
                    && voltage > 0;
                if (el) el.textContent = voltageFresh
                    ? BYD.units.num(voltage, 1) + 'V' : '--';
            }

            // ACC status
            const accEl = document.getElementById('accValue');
            if (accEl) {
                accEl.textContent = status.acc ? BYD.i18n.t('status.on') : BYD.i18n.t('status.off');
                accEl.className = 'status-value ' + (status.acc ? 'on' : 'off');
            }

            // Surveillance status
            const survEl = document.getElementById('survStatus');
            if (survEl) {
                if (status.safeZoneSuppressed || status.inSafeZone) {
                    survEl.textContent = BYD.i18n.t('status.safe');
                    survEl.insertAdjacentHTML('afterbegin', '<svg class="r-inline-ico" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m3 9 9-7 9 7v11a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/><path d="M9 22V12h6v10"/></svg>');
                    survEl.className = 'status-value safe';
                } else {
                    const active = status.gpuSurveillance || false;
                    survEl.textContent = active ? BYD.i18n.t('status.on') : BYD.i18n.t('status.off');
                    survEl.className = 'status-value ' + (active ? 'on' : 'off');
                }
            }

            // Network status (WiFi SSID + IP or Mobile Data)
            this.updateNetworkStatus(status);
            if (window.RemoteAccess && RemoteAccess.updateBluetoothStatus) {
                RemoteAccess.updateBluetoothStatus(status.bluetooth, false);
            }

            // Connection dot
            const connDot = document.getElementById('connDot');
            if (connDot && !offline) {
                connDot.classList.add('connected');
            }

            // EV Battery SOC
            this.updateEvStatus(status);

            // GPS data is now in status.gps - notify map module if exists
            if (status.gps && BYD.map && BYD.map.updateFromStatus) {
                BYD.map.updateFromStatus(status.gps);
            }

            // Notify surveillance module if exists
            if (BYD.surveillance && BYD.surveillance.updateFromStatus) {
                BYD.surveillance.updateFromStatus(status);
            }

            // Notify recording module if exists — drives the Recording Status
            // card (badge + Current State) on recording.html from live state.
            if (BYD.recording && BYD.recording.updateFromStatus) {
                BYD.recording.updateFromStatus(status);
            }

            if (offline) {
                // The saved copy stays on screen, but the poll counts as failed.
                this.pollFailureCount++;
                if (window.RemoteAccess && RemoteAccess.updateBluetoothStatus) {
                    RemoteAccess.updateBluetoothStatus(status.bluetooth, true);
                }
                if (connDot) connDot.classList.remove('connected');
                this._showStaleBanner('disconnected');
                // The worker says whether it has heard from the car yet ('unknown') or not ('down').
                const linkHeader = res.headers.get('X-OverDrive-Link');
                BYD.offline.show(Number(offlineAt), { link: linkHeader === 'unknown' ? 'unknown' : 'down' });
                return null;
            }
            BYD.offline._onLiveStatus(status);

            if (recovered) {
                // Pages restart their own pollers once the link is back.
                setTimeout(function () {
                    try { document.dispatchEvent(new CustomEvent('byd:reconnected')); } catch (ignored) {}
                }, 0);
            }
            return status;
        } catch (e) {
            clearTimeout(deadlineTimer);
            this.lastPollWasCopy = false;
            this.pollFailureCount++;
            if (window.RemoteAccess && RemoteAccess.updateBluetoothStatus) {
                RemoteAccess.updateBluetoothStatus(this.lastStatus && this.lastStatus.bluetooth, true);
            }
            console.warn('[Core] Status refresh failed (' + this.pollFailureCount + '): ' + e);
            // Don't blank the dashboard on a single hiccup — keep the last
            // good values rendered. After a couple of consecutive failures,
            // surface a clear "Disconnected" indicator so the user knows the
            // numbers on screen are no longer fresh.
            if (this.pollFailureCount >= this.POLL_STALE_AFTER_FAILURES) {
                const connDot = document.getElementById('connDot');
                if (connDot) connDot.classList.remove('connected');
                this._showStaleBanner(this.pollFailureCount > 4 ? 'disconnected' : 'stale');
            }
            return null;
        }
    },

    /** The service worker saw the car answer again: poll now while the page shows the saved copy. */
    _onLinkUp() {
        BYD.offline._linkUp();
        if (!BYD.offline.isActive() && !this.lastPollWasCopy) return;
        if (this._pollNow) this._pollNow();
        else this.refreshStatus().catch(function () {});
    },

    /** The phone's service worker copy of /status ({res, status}), or null. Only pages it controls. */
    async _statusCopy() {
        if (!(typeof navigator !== 'undefined' && navigator.serviceWorker && navigator.serviceWorker.controller)) return null;
        var abort = (typeof AbortController !== 'undefined') ? new AbortController() : null;
        var timer = null;
        var timeoutMs = this.STATUS_COPY_TIMEOUT_MS;
        var bound = new Promise(function (resolve, reject) {
            timer = setTimeout(function () {
                if (abort) { try { abort.abort(); } catch (ignored) {} }
                reject(new Error('status copy timed out'));
            }, timeoutMs);
        });
        bound.catch(function () {});
        try {
            var init = { headers: { 'X-OverDrive-Want-Copy': '1' } };
            if (abort) init.signal = abort.signal;
            var res = await Promise.race([fetch('/status', init), bound]);
            if (!res.ok || !res.headers || res.headers.get('X-OverDrive-Offline') == null) return null;
            return { res: res, status: await Promise.race([res.json(), bound]) };
        } catch (e) {
            return null;
        } finally {
            clearTimeout(timer);
        }
    },

    /**
     * Show a small connection-state pill near the sidebar status card.
     * Created lazily so pages without the sidebar (e.g. login) cost nothing.
     * The pill replaces the deviceId text on the device row when stale —
     * keeps the existing two-column status-row layout intact and stays
     * clear of the data-i18n hydration path on the label.
     */
    _showStaleBanner(state) {
        var deviceEl = document.getElementById('deviceId');
        if (!deviceEl) return;
        // Stash the real device id so we can restore it on recovery.
        if (deviceEl.dataset.realText === undefined) {
            deviceEl.dataset.realText = deviceEl.textContent;
        }
        var pill = document.getElementById('connStatePill');
        if (!pill) {
            pill = document.createElement('span');
            pill.id = 'connStatePill';
            // Tight pill sized to fit the .status-value column even on
            // narrow sidebars. Long translations (e.g. Norwegian
            // "Frakoblet") clip with ellipsis rather than push the row out
            // of the card.
            pill.style.cssText = 'padding:2px 6px;border-radius:10px;' +
                'font-size:10px;font-weight:600;letter-spacing:.3px;' +
                'text-transform:uppercase;max-width:100%;display:inline-block;' +
                'overflow:hidden;text-overflow:ellipsis;white-space:nowrap;' +
                'vertical-align:middle;';
            deviceEl.textContent = '';
            deviceEl.appendChild(pill);
        }
        // i18n.t() returns null while the catalog is still loading and the
        // raw key (e.g. "status.disconnected") when loaded but the key is
        // missing in the active locale. Treat both as "fall back to the
        // English label" so the user never sees a dotted-namespace string.
        var i18nLookup = function (key, fallback) {
            if (!window.BYD || !BYD.i18n) return fallback;
            var v = BYD.i18n.t(key);
            return (v && v !== key) ? v : fallback;
        };
        if (state === 'disconnected') {
            pill.textContent = i18nLookup('status.disconnected', 'Disconnected');
            pill.style.background = 'rgba(239,68,68,0.18)';
            pill.style.color = '#ef4444';
        } else {
            pill.textContent = i18nLookup('status.stale', 'Stale');
            pill.style.background = 'rgba(251,191,36,0.18)';
            pill.style.color = '#f59e0b';
        }
        pill.style.display = '';
    },

    _clearStaleBanner() {
        var pill = document.getElementById('connStatePill');
        if (!pill) return;
        // Restore the real device id text so the row reads normally again.
        var deviceEl = document.getElementById('deviceId');
        if (deviceEl) {
            var real = deviceEl.dataset.realText;
            deviceEl.removeAttribute('data-real-text');
            // The next /status tick will overwrite this with the live id;
            // we only need to make the pill go away cleanly.
            deviceEl.textContent = real != null ? real : (this.deviceId || '');
        } else {
            pill.parentNode && pill.parentNode.removeChild(pill);
        }
    },

    /**
     * Update EV battery and charging status - White rims with flow animation
     */
    updateEvStatus(status) {
        const evCard = document.getElementById('evCard');
        if (!evCard) return;

        // Get SOC percentage from status.soc.percent
        let soc = null;
        if (status.soc && status.soc.percent !== undefined) {
            soc = status.soc.percent;
        }

        // Update elements
        const evPercentValue = document.getElementById('evPercentValue');
        const evRange = document.getElementById('evRange');

        // First-load placeholder: server says vehicle data isn't ready yet
        // (BYD binders still binding, ACC just came on, etc.). Show an
        // explicit "Waiting for vehicle…" instead of the silent "--%" that
        // looked like the app was simply broken.
        if (soc === null && status.vehicleDataReady === false && !this.hasEverHadVehicleData) {
            if (evPercentValue) {
                evPercentValue.textContent = (BYD.i18n && BYD.i18n.t('status.waiting_vehicle')) || 'Waiting…';
                evPercentValue.style.fontSize = '11px';
                evPercentValue.style.fontWeight = '600';
                evPercentValue.style.letterSpacing = '.3px';
            }
            if (evRange) evRange.textContent = '—';
            return;
        }
        // We've had real data at some point, or are getting it now — restore
        // the percentage formatting to its default look.
        if (evPercentValue && evPercentValue.style.fontSize) {
            evPercentValue.style.fontSize = '';
            evPercentValue.style.fontWeight = '';
            evPercentValue.style.letterSpacing = '';
        }

        if (soc !== null) {
            const socRounded = Math.round(soc);

            // Update percentage text
            if (evPercentValue) {
                evPercentValue.textContent = `${socRounded}%`;
            }

            // Body-mesh emissive glow. The teal/amber/red ramp + intensity
            // scaling lives in OverdriveEvCard3D — see ev-card-3d.js
            // socRampColor + _applyEmissive. No-op on pages where the 3D
            // shell isn't loaded yet (login.html, dev-only pages).
            if (window.OverdriveAppShell && window.OverdriveAppShell.setSoc) {
                window.OverdriveAppShell.setSoc(soc);
            }
        }

        // Update range from actual API data (electric range only)
        if (evRange) {
            if (status.range && status.range.elecRangeKm !== undefined) {
                // Use electric range from BYD API — convert to user's display unit
                const rangeKm = status.range.elecRangeKm;
                evRange.textContent = BYD.units.dist(rangeKm);
                
                // Add warning styling if range is low
                if (status.range.isCritical) {
                    evRange.classList.add('critical');
                    evRange.classList.remove('low');
                } else if (status.range.isLow) {
                    evRange.classList.add('low');
                    evRange.classList.remove('critical');
                } else {
                    evRange.classList.remove('low', 'critical');
                }
            } else if (soc !== null) {
                // Fallback: estimate range (~4km per %)
                const estimatedRange = Math.round(soc * 4);
                evRange.textContent = '~' + BYD.units.dist(estimatedRange);
                evRange.classList.remove('low', 'critical');
            }
        }

        // Charging state
        const evPower = document.getElementById('evPower');

        let isCharging = false;
        let powerKW = 0;

        if (status.charging) {
            var stateName = status.charging.stateName || '';
            powerKW = status.charging.chargingPowerKW || 0;
            var isEstimated = status.charging.isEstimated || false;
            var powerSource = status.charging.powerSource || 'none';
            
            // Determine if actively charging. TRUST THE SERVER'S OWN VERDICT when it sends one: it
            // fuses BMS state, the power MCU and the CV-taper flag, none of which can be re-derived
            // from a state name here. Re-deriving it locally rendered a live taper as "not charging",
            // because the taper deliberately keeps the FINISHED state name and its rate can be
            // unresolved (0) early on. The name/power test remains as a fallback for older daemons
            // that do not send the field.
            if (typeof status.charging.charging === 'boolean') {
                isCharging = status.charging.charging;
            } else {
                var chargingStates = ['Charging', 'DC Charging', 'AC Charging', 'Fast Charging'];
                isCharging = chargingStates.some(function(s) { return stateName.toLowerCase().indexOf(s.toLowerCase()) >= 0; }) || powerKW > 0;
            }
            // Never let a carried positive value survive an authoritative stop.
            if (!isCharging) powerKW = 0;
        }

        // Update power display
        if (evPower) {
            if (isCharging) {
                if (powerKW > 0 && powerSource !== 'nominalPlaceholder') {
                    evPower.textContent = (isEstimated ? '~' : '')
                        + BYD.units.num(powerKW, 1) + ' kW';
                } else {
                    // The nominal placeholder is not a measurement. Keep the charging
                    // state visible until a direct or data-derived value is available.
                    evPower.textContent = BYD.i18n.t('status.charging') || 'Charging';
                }
            } else {
                evPower.textContent = '-- kW';
            }
        }

        // Charging state. The body-overlay sweep + bolt-icon scale-in
        // are driven by toggling the .charging class on the card root.
        // We forward the live charging power (kW) so the sweep
        // animation duration scales with charging speed — DC fast
        // visibly snaps; AC trickle crawls.
        if (isCharging) evCard.classList.add('charging');
        else            evCard.classList.remove('charging');
        if (window.OverdriveAppShell && window.OverdriveAppShell.setCharging) {
            window.OverdriveAppShell.setCharging(isCharging, powerKW);
        }

        // SOH display
        const evSohEl = document.getElementById('evSohValue');
        const evSohRow = document.getElementById('evSohRow');
        if (evSohEl && status.soh && status.soh.percent > 0) {
            evSohEl.textContent = BYD.units.num(status.soh.percent, 1) + '%';
            evSohEl.style.color = status.soh.percent >= 90 ? 'var(--success)' : status.soh.percent >= 80 ? 'var(--primary)' : status.soh.percent >= 70 ? 'var(--warning)' : 'var(--danger)';
            if (evSohRow) evSohRow.style.display = '';
        }

        // Stash the live HAL range so the sidebar can show the car's built-in
        // fuel + total range immediately (PHEV), upgrading to the learned
        // "Personalized" estimate once enough trips accumulate.
        this._lastRange = status.range || null;

        // Personalized range from trip analytics
        this.updatePersonalizedRange();

        // Fuel card (PHEV only) — show only if real fuel data is available
        const fuelCard = document.getElementById('fuelCard');
        if (fuelCard && status.range) {
            var fuelPct = status.range.fuelPercent;
            var fuelKm = status.range.fuelKm;
            if (fuelPct && fuelPct > 0) {
                fuelCard.style.display = '';
                const fuelPercentEl = document.getElementById('fuelPercentValue');
                const fuelBarFill = document.getElementById('fuelBarFill');
                if (fuelPercentEl) fuelPercentEl.textContent = Math.round(fuelPct) + '%';
                if (fuelBarFill) fuelBarFill.style.width = Math.min(100, fuelPct) + '%';
                if (fuelPercentEl) {
                    fuelPercentEl.style.color = fuelPct <= 15 ? '#EF4444' : fuelPct <= 30 ? '#F59E0B' : '#FBBF24';
                }
            } else {
                fuelCard.style.display = 'none';
            }
        }
    },

    /**
     * Update network status indicator in sidebar.
     * Shows WiFi SSID + IP, or "Mobile Data", or "No Network".
     */
    updateNetworkStatus(status) {
        const netEl = document.getElementById('networkValue');
        const netIcon = document.getElementById('networkIcon');
        if (!netEl) return;

        // The label names the connection; the value holds only its address.
        const net = status.network;
        const showAddress = (ip) => {
            netEl.textContent = ip || '--';
            netEl.className = ip ? 'status-value on net-addr' : 'status-value';
            if (ip) netEl.setAttribute('title', ip); else netEl.removeAttribute('title');
        };
        if (!net) {
            this._setNetworkLabel('status.network', null);
            showAddress('');
            if (netIcon) netIcon.innerHTML = this._wifiSvg();
            return;
        }

        if (net.type === 'wifi') {
            this._setNetworkLabel('status.wifi', net.ssid || null);
            showAddress(net.ip || '');
            if (netIcon) netIcon.innerHTML = this._wifiSvg();
        } else if (net.type === 'cellular') {
            this._setNetworkLabel('status.mobile_data', null);
            showAddress(net.ip || '');
            if (netIcon) netIcon.innerHTML = this._cellSvg();
        } else {
            this._setNetworkLabel('status.no_network', null);
            showAddress('');
            netEl.className = 'status-value off';
            if (netIcon) netIcon.innerHTML = this._wifiOffSvg();
        }
    },

    /** Rewrites the network row's label text and its i18n key, so a language switch keeps it. */
    _setNetworkLabel(key, tooltip) {
        const icon = document.getElementById('networkIcon');
        const label = icon && icon.parentNode;
        if (!label || !label.setAttribute) return;
        label.setAttribute('data-i18n', key);
        if (tooltip) label.setAttribute('title', tooltip); else label.removeAttribute('title');
        const text = BYD.i18n.t(key);
        if (text == null || text === key) return;
        for (let i = 0; i < label.childNodes.length; i++) {
            const node = label.childNodes[i];
            if (node.nodeType === 3 && node.nodeValue.replace(/\s/g, '').length > 0) {
                node.nodeValue = text;
                return;
            }
        }
        label.appendChild(document.createTextNode(text));
    },

    /** Escape HTML */
    _esc(s) { const d = document.createElement('div'); d.textContent = s; return d.innerHTML; },

    /** WiFi SVG icon */
    _wifiSvg() {
        return '<svg class="status-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M5 12.55a11 11 0 0 1 14.08 0"/><path d="M1.42 9a16 16 0 0 1 21.16 0"/><path d="M8.53 16.11a6 6 0 0 1 6.95 0"/><circle cx="12" cy="20" r="1"/></svg>';
    },

    /** Cellular SVG icon */
    _cellSvg() {
        return '<svg class="status-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="2" y="17" width="4" height="5"/><rect x="7" y="12" width="4" height="10"/><rect x="12" y="7" width="4" height="15"/><rect x="17" y="2" width="4" height="20"/></svg>';
    },

    /** WiFi-off SVG icon */
    _wifiOffSvg() {
        return '<svg class="status-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="1" y1="1" x2="23" y2="23"/><path d="M16.72 11.06A10.94 10.94 0 0 1 19 12.55"/><path d="M5 12.55a10.94 10.94 0 0 1 5.17-2.39"/><path d="M10.71 5.05A16 16 0 0 1 22.56 9"/><path d="M1.42 9a15.91 15.91 0 0 1 4.7-2.88"/><path d="M8.53 16.11a6 6 0 0 1 6.95 0"/><circle cx="12" cy="20" r="1"/></svg>';
    },

    /**
     * Fetch and display personalized range estimates from trip analytics.
     *
     * Three rows are toggled in the sidebar:
     *   • EV-card Personalized      — electric km (BEV + PHEV)
     *   • EV-card Combined          — electric + petrol total (PHEV with petrol bucket)
     *   • Fuel-card Personalized    — petrol km (PHEV with petrol bucket)
     *
     * Session-cached for ~60 s so the sidebar isn't refetching on every
     * status tick, but expires so a user who just set tankCapacityL sees
     * the petrol leg appear on the next status refresh rather than after
     * a full page reload.
     */
    _parseRangeEstimate(node) {
        if (!node) return null;
        function positive(camelKey, snakeKey) {
            var raw = node[camelKey];
            if (raw === undefined || raw === null) raw = node[snakeKey];
            var value = Number(raw);
            return isFinite(value) && value > 0 ? value : 0;
        }

        var predictedKm = positive('predictedRangeKm', 'predicted_range_km');
        if (predictedKm <= 0) return null;
        var lowerKm = positive('lowerBoundKm', 'lower_bound_km') || predictedKm;
        var upperKm = positive('upperBoundKm', 'upper_bound_km') || predictedKm;
        if (lowerKm > upperKm) {
            var swap = lowerKm;
            lowerKm = upperKm;
            upperKm = swap;
        }
        var sampleCount = Number(node.sampleCount);
        if (!isFinite(sampleCount) || sampleCount < 0) sampleCount = 0;

        return {
            predictedKm: predictedKm,
            lowerKm: lowerKm,
            upperKm: upperKm,
            sampleCount: Math.round(sampleCount)
        };
    },

    _buildPersonalizedRangeSnapshot() {
        function positive(value) {
            return typeof value === 'number' && isFinite(value) && value > 0
                ? value : 0;
        }

        var hal = this._lastRange || {};
        var evEstimate = this._personalizedEvEstimate || null;
        var fuelEstimate = this._personalizedFuelEstimate || null;
        var halEvKm = positive(hal.elecRangeKm);
        var halFuelKm = positive(hal.fuelRangeKm);
        var halTotalKm = positive(hal.totalRangeKm);
        var isPhev = hal.isPhev === true
            || halFuelKm > 0
            || fuelEstimate !== null
            || (typeof hal.fuelPercent === 'number' && isFinite(hal.fuelPercent));
        var hasLearnedRange = evEstimate !== null || fuelEstimate !== null;
        var resolvedEvKm = evEstimate ? evEstimate.predictedKm : halEvKm;
        var resolvedFuelKm = isPhev
            ? (fuelEstimate ? fuelEstimate.predictedKm : halFuelKm) : 0;
        var vehicleKm = isPhev
            ? (halTotalKm || (halEvKm + halFuelKm))
            : (halTotalKm || halEvKm);
        var personalizedKm = 0;
        if (hasLearnedRange) {
            personalizedKm = isPhev
                ? (positive(this._personalizedTotalKm)
                    || (resolvedEvKm + resolvedFuelKm))
                : (evEstimate ? evEstimate.predictedKm : 0);
        }

        var lowerKm = 0;
        var upperKm = 0;
        if (personalizedKm > 0) {
            if (isPhev) {
                lowerKm = (evEstimate ? evEstimate.lowerKm : halEvKm)
                    + (fuelEstimate ? fuelEstimate.lowerKm : halFuelKm);
                upperKm = (evEstimate ? evEstimate.upperKm : halEvKm)
                    + (fuelEstimate ? fuelEstimate.upperKm : halFuelKm);
            } else if (evEstimate) {
                lowerKm = evEstimate.lowerKm;
                upperKm = evEstimate.upperKm;
            }
        }

        return {
            available: hasLearnedRange && personalizedKm > 0,
            isPhev: isPhev,
            personalizedKm: personalizedKm,
            vehicleKm: vehicleKm,
            resolvedEvKm: resolvedEvKm,
            resolvedFuelKm: resolvedFuelKm,
            lowerKm: lowerKm,
            upperKm: upperKm,
            sampleCount: (evEstimate ? evEstimate.sampleCount : 0)
                + (fuelEstimate ? fuelEstimate.sampleCount : 0)
        };
    },

    _publishPersonalizedRange() {
        var snapshot = this._buildPersonalizedRangeSnapshot();
        this.personalizedRangeSnapshot = snapshot;
        if (BYD.dashboard
                && typeof BYD.dashboard.updatePersonalizedRange === 'function') {
            BYD.dashboard.updatePersonalizedRange(snapshot);
        }
    },

    async updatePersonalizedRange() {
        const pRow = document.getElementById('evPersonalizedRow');
        const pVal = document.getElementById('evPersonalizedRange');
        const cRow = document.getElementById('evCombinedRow');
        const cVal = document.getElementById('evCombinedRange');
        const fRow = document.getElementById('fuelPersonalizedRow');
        const fVal = document.getElementById('fuelPersonalizedRange');
        if (!pRow || !pVal) return;

        var now = Date.now();
        var TTL_MS = 60000;
        if (this._personalizedRangeInFlight || (this._personalizedRangeFetched
                && this._personalizedRangeFetchedAt
                && (now - this._personalizedRangeFetchedAt) < TTL_MS)) {
            this._renderPersonalizedRange();
            return;
        }

        // Status ticks do not await this secondary request. Bound its lifetime
        // so a stalled response cannot wedge the single-flight guard.
        this._personalizedRangeInFlight = true;
        let timer;
        try {
            const abort = typeof AbortController !== 'undefined' ? new AbortController() : null;
            const deadline = new Promise(function (resolve, reject) {
                timer = setTimeout(function () {
                    if (abort) { try { abort.abort(); } catch (ignored) {} }
                    reject(new Error('range request timed out'));
                }, 15000);
            });
            const resp = await Promise.race([
                abort ? fetch('/api/trips/range', { signal: abort.signal }) : fetch('/api/trips/range'),
                deadline
            ]);
            const data = await Promise.race([resp.json(), deadline]);
            this._personalizedRangeFetched = true;
            this._personalizedRangeFetchedAt = now;
            this._personalizedRangeKm = 0;
            this._personalizedFuelKm = 0;
            this._personalizedTotalKm = 0;
            this._personalizedEvEstimate = data.success
                ? this._parseRangeEstimate(data.range) : null;
            this._personalizedFuelEstimate = data.success
                ? this._parseRangeEstimate(data.fuelRange) : null;
            if (this._personalizedEvEstimate) {
                this._personalizedRangeKm =
                    Math.round(this._personalizedEvEstimate.predictedKm);
            }
            if (this._personalizedFuelEstimate) {
                this._personalizedFuelKm =
                    Math.round(this._personalizedFuelEstimate.predictedKm);
            }
            if (data.success && data.totalRangeKm > 0) {
                this._personalizedTotalKm = Math.round(data.totalRangeKm);
            }
            this._renderPersonalizedRange();
        } catch (e) {
            this._personalizedRangeFetched = true;
            this._personalizedRangeFetchedAt = now;
            this._renderPersonalizedRange();
        } finally {
            clearTimeout(timer);
            this._personalizedRangeInFlight = false;
        }
    },

    /** Apply cached personalized range values to the sidebar DOM. */
    _renderPersonalizedRange() {
        const pRow = document.getElementById('evPersonalizedRow');
        const pVal = document.getElementById('evPersonalizedRange');
        const cRow = document.getElementById('evCombinedRow');
        const cVal = document.getElementById('evCombinedRange');
        const fRow = document.getElementById('fuelPersonalizedRow');
        const fVal = document.getElementById('fuelPersonalizedRange');

        if (pRow && pVal) {
            if (this._personalizedRangeKm > 0) {
                pRow.style.display = 'flex';
                pVal.textContent = BYD.units.dist(this._personalizedRangeKm);
            } else {
                pRow.style.display = 'none';
            }
        }
        // HAL range as the immediate fallback when the learned estimate isn't
        // ready yet (no tank capacity set / too few fuel trips). The car's
        // built-in fuel + total range are always present on a PHEV, so the rows
        // show real numbers right away and upgrade to "Personalized" later.
        var hal = this._lastRange || {};
        var halFuelKm = (typeof hal.fuelRangeKm === 'number' && hal.fuelRangeKm > 0)
            ? hal.fuelRangeKm : 0;
        var halTotalKm = (typeof hal.totalRangeKm === 'number' && hal.totalRangeKm > 0)
            ? hal.totalRangeKm : 0;

        if (fRow && fVal) {
            // Learned petrol estimate first, else the HAL fuel range.
            var fuelKm = this._personalizedFuelKm > 0 ? this._personalizedFuelKm : halFuelKm;
            if (fuelKm > 0) {
                fRow.style.display = 'flex';
                fVal.textContent = BYD.units.dist(fuelKm);
            } else {
                fRow.style.display = 'none';
            }
        }
        if (cRow && cVal) {
            // Prefer the learned combined total (both legs present). Otherwise
            // fall back to the HAL total range — but only on a PHEV (HAL fuel
            // leg present), so a BEV never shows a redundant "Combined" row that
            // just mirrors its EV range.
            var combinedKm = 0;
            if (this._personalizedTotalKm > 0
                    && this._personalizedRangeKm > 0
                    && this._personalizedFuelKm > 0) {
                combinedKm = this._personalizedTotalKm;
            } else if (halTotalKm > 0 && halFuelKm > 0) {
                combinedKm = halTotalKm;
            }
            if (combinedKm > 0) {
                cRow.style.display = 'flex';
                cVal.textContent = BYD.units.dist(combinedKm);
            } else {
                cRow.style.display = 'none';
            }
        }
        this._publishPersonalizedRange();
    },

    /**
     * Show toast notification.
     *
     * Defensive against catalog races: callers commonly do
     *   toast(BYD.i18n.t('foo.bar'), 'success')
     * and BYD.i18n.t() returns null when the catalog hasn't finished
     * loading yet. textContent = null paints an empty toast pill (a
     * black box with no visible message), which reads as "something
     * happened but I have no idea what". Fall back to a generic label
     * keyed off the toast type so the user always sees acknowledging
     * text. Same idea covers undefined / empty string callers.
     *
     * The exit animation references @keyframes slideIn (not slideUp,
     * which is what the entrance uses) — defined on pages that need it
     * (e.g. notifications.html). On pages without that keyframe the
     * animation is a no-op and the toast is removed by the setTimeout
     * regardless, so this isn't a regression.
     */
    toast(message, type = 'info', duration = 3000) {
        const container = document.getElementById('toastContainer');
        if (!container) return;

        let text = message;
        if (text == null || text === '') {
            // Try the i18n catalog first; if it hasn't loaded yet (the
            // common race that produces empty toasts in the WebView), fall
            // back to a typed English string so the user always sees text.
            const tr = BYD.i18n && BYD.i18n.t ? BYD.i18n.t.bind(BYD.i18n) : null;
            switch (type) {
                case 'success': text = (tr && tr('toast.fallback_success')) || 'Saved'; break;
                case 'error':   text = (tr && tr('toast.fallback_error'))   || 'Something went wrong'; break;
                case 'warning': text = (tr && tr('toast.fallback_warning')) || 'Warning'; break;
                default:        text = (tr && tr('toast.fallback_info'))    || 'Done';
            }
        }

        const toast = document.createElement('div');
        toast.className = 'toast ' + type;
        toast.textContent = text;
        container.appendChild(toast);

        setTimeout(() => {
            toast.style.animation = 'slideIn 0.4s ease reverse';
            setTimeout(() => toast.remove(), 400);
        }, duration);
    }
};

// The phone's service worker posts od-link-up when the car answers again after an outage.
try {
    if (navigator.serviceWorker && typeof navigator.serviceWorker.addEventListener === 'function') {
        navigator.serviceWorker.addEventListener('message', function (e) {
            var type = e && e.data && e.data.type;
            if (type === 'od-link-up') BYD.core._onLinkUp();
            else if (type === 'od-edge-page') BYD.offline._edgePage();
        });
    }
} catch (e) { /* no service worker access here */ }

// Expose toast globally for convenience
BYD.utils = BYD.utils || {};
BYD.utils.toast = (msg, type) => BYD.core.toast(msg, type);

/** Format actual radio telemetry, never a saved preference or phone connection. */
BYD.utils.bluetoothStatus = function (radio, extraAgeMs, transportStale) {
    radio = radio || {};
    var states = { 10: 'off', 11: 'turning_on', 12: 'on', 13: 'turning_off' };
    var nativeState = typeof radio.state === 'number' ? states[radio.state] : null;
    var age = typeof radio.ageMs === 'number' && isFinite(radio.ageMs) && radio.ageMs >= 0
        ? radio.ageMs : null;
    var extra = typeof extraAgeMs === 'number' && isFinite(extraAgeMs) && extraAgeMs >= 0
        ? extraAgeMs : 0;
    var maxAge = typeof radio.maxAgeMs === 'number' && isFinite(radio.maxAgeMs) && radio.maxAgeMs > 0
        ? radio.maxAgeMs : 15000;
    var fresh = !transportStale && radio.available === true && radio.fresh === true &&
        nativeState && age !== null && age + extra <= maxAge;
    var state = fresh ? nativeState : nativeState ? 'stale' :
        radio.status === 'unavailable' ? 'unavailable' : 'unknown';
    function tr(key, fallback, params) {
        var value = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key, params) : null;
        if (!value || value === key) {
            value = fallback;
            if (params) Object.keys(params).forEach(function (name) {
                value = value.replace('{' + name + '}', params[name]);
            });
        }
        return value;
    }
    function label(key) {
        var labels = {
            on: ['status.on', 'ON'], off: ['status.off', 'OFF'],
            turning_on: ['status.bluetooth_turning_on', 'Turning on'],
            turning_off: ['status.bluetooth_turning_off', 'Turning off'],
            unknown: ['status.unknown', 'Unknown'], unavailable: ['status.unavailable', 'Unavailable'],
            stale: ['status.stale', 'Stale']
        };
        return tr(labels[key][0], labels[key][1]);
    }
    return {
        state: state, label: label(state), fresh: !!fresh,
        enabled: fresh ? nativeState === 'on' : null,
        detail: state === 'stale'
            ? tr('status.bluetooth_last_reported', 'Last reported: {state}', { state: label(nativeState) })
            : state === 'unknown' ? tr('status.bluetooth_waiting', 'Waiting for car Bluetooth status')
            : state === 'unavailable' ? tr('status.bluetooth_unavailable', 'Bluetooth radio unavailable')
            : tr('status.bluetooth_radio', 'Car Bluetooth radio')
    };
};

/**
 * Scroll the page back to the top of a list after it is replaced under the
 * user — paging a catalog, applying a filter, changing a sort. Landing on
 * page 2 still scrolled halfway down shows the middle of the new list, and
 * the user has to scroll up to find out where they are.
 *
 * `anchor` (optional) is the list container. When the page scroller is the
 * DOCUMENT (the usual case in this layout: html/body/.app-layout/.main-content
 * are all min-height only, so nothing is height-bounded and no ancestor
 * establishes an internal scroller), scrolling to absolute 0 would hide the
 * pagination controls and the filter bar. Instead we scroll so the anchor's
 * top sits just under the sticky .page-header — the user sees the first row of
 * the new page with its controls still in view.
 *
 * Resets every plausible scroller (window + documentElement + body + any
 * height-bounded ancestor of the anchor), because which one is live depends on
 * the page. Same belt-and-braces approach as the tab switcher in app-tabs.js.
 * Instant, never smooth: a smooth scroll would race the list re-render.
 */
BYD.utils.scrollToTop = function (anchor) {
    // 1. Any real overflow scroller between the anchor and the document. A page
    //    that DOES bound its list height (e.g. a two-pane layout) scrolls here,
    //    and the document reset below would be a no-op for it.
    var el = anchor && anchor.parentNode ? anchor.parentNode : null;
    for (var hops = 0; el && el.nodeType === 1 && hops < 12; hops++) {
        if (el.scrollHeight > el.clientHeight + 1) {
            var oy = '';
            try { oy = window.getComputedStyle(el).overflowY; } catch (e) { oy = ''; }
            if (oy === 'auto' || oy === 'scroll' || oy === 'overlay') { el.scrollTop = 0; break; }
        }
        el = el.parentNode;
    }

    // 2. The document scroller. Offset by the sticky header so the list's own
    //    controls stay on screen; absolute 0 when there's no anchor to align to.
    var top = 0;
    if (anchor && anchor.getBoundingClientRect) {
        var doc = document.documentElement;
        var cur = window.pageYOffset || (doc ? doc.scrollTop : 0) || (document.body ? document.body.scrollTop : 0) || 0;
        var header = document.querySelector('.page-header');
        var headerH = header ? header.getBoundingClientRect().height : 0;
        // Absolute document offset of the anchor, less the sticky header that
        // would otherwise cover its first rows, less a small breathing margin.
        top = Math.max(0, cur + anchor.getBoundingClientRect().top - headerH - 12);
        // Already at or above the target (short list, or the user never scrolled)
        // → don't scroll DOWN to it; that would feel like a jump for no reason.
        if (cur <= top) top = cur;
    }
    try { window.scrollTo(0, top); } catch (e) { /* ignore */ }
    if (document.documentElement) document.documentElement.scrollTop = top;
    if (document.body) document.body.scrollTop = top;
    // Defensive: .page-body is a declared overflow-y:auto container, so reset it
    // too in case a page ever makes it height-bounded and thus actually scroll.
    var pageBody = document.querySelector('.page-body');
    if (pageBody) pageBody.scrollTop = 0;
};

/**
 * Themed alert/confirm replacements. Native window.alert / window.confirm
 * paint the OS chrome (white panel + system font + "127.0.0.1 says…"
 * header inside the head-unit WebView), which breaks the dark Material
 * surface and leaks the loopback origin into the UI. These helpers reuse
 * the existing .modal-backdrop + .modal-card styling (see
 * shared/styles.css and the SOH capacity modal on performance.html) so
 * popups match the rest of the page.
 *
 * Both helpers return a Promise:
 *   - alertDialog resolves once the user dismisses.
 *   - confirmDialog resolves true on confirm, false on cancel / backdrop click / Esc.
 *
 * Each call mounts a one-shot DOM node and tears it down on dismiss —
 * the helpers don't keep persistent state, so calling them in quick
 * succession is safe.
 */
BYD.utils._modalEscBound = false;
BYD.utils._modalStack = [];
BYD.utils._modalSequence = 0;
BYD.utils._dismissTopModal = function (result) {
    var top = BYD.utils._modalStack.pop();
    if (top) top.dismiss(result);
};
BYD.utils._ensureModalEscHandler = function () {
    if (BYD.utils._modalEscBound) return;
    BYD.utils._modalEscBound = true;
    document.addEventListener('keydown', function (ev) {
        if (ev.key !== 'Escape' || BYD.utils._modalStack.length === 0) return;
        ev.preventDefault();
        BYD.utils._dismissTopModal(false);
    });
};

BYD.utils._showModal = function (opts) {
    return new Promise(function (resolve) {
        BYD.utils._ensureModalEscHandler();

        var backdrop = document.createElement('div');
        backdrop.className = 'modal-backdrop';
        backdrop.setAttribute('role', 'presentation');
        // .modal-backdrop's stylesheet rule already sets display:flex; we
        // just need to make sure the inline display:none guard the SOH
        // template uses isn't inherited here.
        backdrop.style.display = 'flex';

        var card = document.createElement('div');
        card.className = 'modal-card';
        card.setAttribute('role', 'dialog');
        card.setAttribute('aria-modal', 'true');

        // Each open dialog needs its own title and description references.
        var modalId = 'ot-modal-' + (++BYD.utils._modalSequence);
        // Title + body — text content only, never raw HTML.
        if (opts.title) {
            var h = document.createElement('h3');
            h.className = 'soh-modal-title';
            h.id = modalId + '-title';
            card.setAttribute('aria-labelledby', h.id);
            h.textContent = opts.title;
            card.appendChild(h);
        }
        if (opts.body) {
            var p = document.createElement('p');
            p.style.margin = opts.prompt ? '0 0 12px 0' : '0 0 4px 0';
            p.style.fontSize = '14px';
            p.style.lineHeight = '1.5';
            p.style.color = 'var(--text-secondary, var(--text-primary))';
            p.style.whiteSpace = 'pre-wrap';
            p.id = modalId + '-description';
            card.setAttribute('aria-describedby', p.id);
            p.textContent = opts.body;
            card.appendChild(p);
        }

        var input = null;
        if (opts.prompt) {
            input = document.createElement('input');
            input.type = opts.inputType || 'text';
            input.value = opts.promptValue || '';
            input.placeholder = opts.promptPlaceholder || '';
            input.setAttribute('aria-label',
                opts.promptLabel || opts.title || opts.body || 'Input');
            if (opts.inputMode) input.setAttribute('inputmode', opts.inputMode);
            input.style.width = '100%';
            input.style.boxSizing = 'border-box';
            input.style.padding = '10px 12px';
            input.style.marginBottom = '18px';
            input.style.border = '1px solid var(--border-subtle, #ccc)';
            input.style.borderRadius = 'var(--radius-md, 8px)';
            input.style.background = 'var(--bg-surface, #fff)';
            input.style.color = 'var(--text-primary, #000)';
            input.style.fontSize = '15px';
            input.style.outline = 'none';
            input.addEventListener('focus', function () {
                input.style.borderColor = 'var(--brand-primary, #007AFF)';
            });
            input.addEventListener('blur', function () {
                input.style.borderColor = 'var(--border-subtle, #ccc)';
            });
            input.addEventListener('keydown', function (ev) {
                if (ev.key === 'Enter') {
                    ev.preventDefault();
                    dismiss(true);
                }
            });
            card.appendChild(input);
        }

        var actions = document.createElement('div');
        actions.className = 'soh-modal-actions';

        // Optional Cancel — confirm dialogs always have one; alerts skip it.
        if (opts.cancelLabel) {
            var cancelBtn = document.createElement('button');
            cancelBtn.className = 'btn btn-secondary';
            cancelBtn.type = 'button';
            cancelBtn.textContent = opts.cancelLabel;
            cancelBtn.addEventListener('click', function () { dismiss(false); });
            actions.appendChild(cancelBtn);
        }

        var confirmBtn = document.createElement('button');
        // btn-danger for destructive confirms, btn-primary for everything else.
        var confirmClass = opts.danger ? 'btn btn-danger' : 'btn btn-primary';
        confirmBtn.className = confirmClass;
        confirmBtn.type = 'button';
        confirmBtn.textContent = opts.confirmLabel || 'OK';
        confirmBtn.addEventListener('click', function () { dismiss(true); });
        actions.appendChild(confirmBtn);

        card.appendChild(actions);
        backdrop.appendChild(card);

        // Backdrop click closes (acts as cancel for confirm, dismiss for alert).
        backdrop.addEventListener('click', function (ev) {
            if (ev.target === backdrop) dismiss(false);
        });

        var prevFocus = document.activeElement;
        document.body.appendChild(backdrop);

        try {
            if (input) input.focus();
            else if (opts.danger && cancelBtn) cancelBtn.focus();
            else confirmBtn.focus();
        } catch (e) {}

        var entry = { dismiss: dismiss };
        BYD.utils._modalStack.push(entry);

        function dismiss(result) {
            // Idempotent — backdrop click + button click + Esc could all race.
            if (entry._done) return;
            entry._done = true;
            try { backdrop.remove(); } catch (e) {}
            try { if (prevFocus && prevFocus.focus) prevFocus.focus(); } catch (e) {}
            // Pop from stack if still there (e.g. button click path).
            var idx = BYD.utils._modalStack.indexOf(entry);
            if (idx !== -1) BYD.utils._modalStack.splice(idx, 1);
            resolve(opts.prompt ? (result ? input.value : null) : result);
        }
    });
};

/**
 * Themed alert. Returns a Promise<void> that resolves on dismiss.
 *   BYD.utils.alertDialog({ title: 'Upload failed', body: 'The file is too large.' })
 */
BYD.utils.alertDialog = function (opts) {
    opts = opts || {};
    var t = BYD.i18n && BYD.i18n.t ? BYD.i18n.t.bind(BYD.i18n) : null;
    return BYD.utils._showModal({
        title: opts.title || (t && t('common.notice')) || 'Notice',
        body: opts.body || '',
        confirmLabel: opts.confirmLabel || (t && t('common.ok')) || 'OK',
        danger: false
    });
};

/**
 * Themed confirm. Returns a Promise<boolean>.
 *   const ok = await BYD.utils.confirmDialog({
 *       title: 'Remove image?',
 *       body: 'This cannot be undone.',
 *       confirmLabel: 'Remove',
 *       danger: true
 *   });
 *   if (!ok) return;
 */
BYD.utils.confirmDialog = function (opts) {
    opts = opts || {};
    var t = BYD.i18n && BYD.i18n.t ? BYD.i18n.t.bind(BYD.i18n) : null;
    return BYD.utils._showModal({
        title: opts.title || (t && t('common.confirm')) || 'Confirm',
        body: opts.body || '',
        confirmLabel: opts.confirmLabel || (t && t('common.ok')) || 'OK',
        cancelLabel: opts.cancelLabel || (t && t('common.cancel')) || 'Cancel',
        danger: opts.danger === true
    });
};

/** Themed input prompt. Resolves to the entered string, or null when canceled. */
BYD.utils.promptDialog = function (opts) {
    opts = opts || {};
    var t = BYD.i18n && BYD.i18n.t ? BYD.i18n.t.bind(BYD.i18n) : null;
    return BYD.utils._showModal({
        title: opts.title || (t && t('common.notice')) || 'Notice',
        body: opts.body || '',
        confirmLabel: opts.confirmLabel || (t && t('common.ok')) || 'OK',
        cancelLabel: opts.cancelLabel || (t && t('common.cancel')) || 'Cancel',
        prompt: true,
        promptValue: opts.value || '',
        promptPlaceholder: opts.placeholder || '',
        promptLabel: opts.label || '',
        inputType: opts.inputType || 'text',
        inputMode: opts.inputMode || ''
    });
};

// Auto-load the language picker on every page that includes core.js so we
// don't have to touch every HTML file. Picker mounts itself once the DOM is
// ready and a sidebar-footer is found (login page has no sidebar — picker
// silently no-ops there).
(function () {
    if (document.querySelector('script[data-byd-lang-picker]')) return;
    var s = document.createElement('script');
    s.src = '/shared/lang-picker.js';
    s.async = true;
    s.setAttribute('data-byd-lang-picker', '1');
    (document.head || document.documentElement).appendChild(s);
})();

// Sliders: the browser moves the thumb as soon as a finger lands on the track, so scrolling
// the page from a slider changed its value. By touch, only a sideways slide or a tap sets it now;
// until then the slider's input/change events are held and its value put back.
(function () {
    var SLOP_PX = 6;
    // A touch this soon after a scroll event is stopping a fling, not tapping.
    var FLING_MS = 120;
    var LISTEN = { capture: true, passive: true };
    // Per slider, so a finger resting elsewhere on the screen changes nothing.
    var touched = new WeakMap();
    var lastScroll = 0;

    function hold(e) {
        var t = touched.get(e.target);
        if (!t || t.sliding) return;
        e.stopImmediatePropagation();
        if (e.target.value === t.value) return;
        t.tapValue = e.target.value;
        e.target.value = t.value;
    }

    function end(e) {
        var el = e.target;
        var t = touched.get(el);
        if (!t || e.targetTouches.length) return;
        if (e.type === 'touchend' && !t.sliding && !t.ignored && t.tapValue !== undefined) {
            t.sliding = true;
            el.value = t.tapValue;
            el.dispatchEvent(new Event('input', { bubbles: true }));
        }
        // The browser's own change event comes right after this one.
        setTimeout(function () { if (touched.get(el) === t) touched.delete(el); }, 0);
    }

    window.addEventListener('scroll', function () { lastScroll = Date.now(); }, LISTEN);
    window.addEventListener('touchstart', function (e) {
        var el = e.target;
        if (el.tagName !== 'INPUT' || el.type !== 'range' || el.disabled) return;
        if (e.targetTouches.length > 1) {
            if (touched.has(el)) touched.get(el).ignored = true;
            return;
        }
        // The page can't scroll from these (video player), so there is nothing to tell apart.
        if (getComputedStyle(el).touchAction === 'none') return;
        touched.set(el, {
            value: el.value, x: e.targetTouches[0].clientX, y: e.targetTouches[0].clientY,
            sliding: false, scrolling: false, ignored: Date.now() - lastScroll < FLING_MS
        });
    }, LISTEN);
    window.addEventListener('touchmove', function (e) {
        var t = touched.get(e.target);
        if (!t || t.sliding || t.scrolling) return;
        var dx = Math.abs(e.targetTouches[0].clientX - t.x);
        var dy = Math.abs(e.targetTouches[0].clientY - t.y);
        if (Math.max(dx, dy) < SLOP_PX) return;
        if (dx > dy) t.sliding = true;
        else t.scrolling = t.ignored = true;
    }, LISTEN);
    window.addEventListener('touchend', end, LISTEN);
    window.addEventListener('touchcancel', end, LISTEN);
    window.addEventListener('input', hold, true);
    window.addEventListener('change', hold, true);
})();
