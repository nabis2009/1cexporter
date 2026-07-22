/**
 * Theme & Density Manager — Adaptive Multi-Density design system.
 *
 * Manages two independent settings persisted in localStorage:
 *   - ui-theme:   'light' | 'dark'   → data-theme attribute on <body>
 *   - ui-density: 'comfortable' | 'compact' → data-density attribute on <body>
 *
 * Toggle button active state is driven purely by CSS attribute selectors
 * (see layout.css), so no JS class toggling is needed.
 *
 * Initialisation runs synchronously at the start of <body> to prevent FOUC.
 */
(function () {
    'use strict';

    var THEME_KEY   = 'ui-theme';
    var DENSITY_KEY = 'ui-density';

    /* ---------- helpers ---------- */

    function prefersDark() {
        return window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches;
    }

    function applyAttr(attr, value) {
        var el = document.body || document.documentElement;
        if (value) {
            el.setAttribute(attr, value);
        } else {
            el.removeAttribute(attr);
        }
    }

    /* ---------- public API ---------- */

    function setTheme(theme) {
        applyAttr('data-theme', theme === 'dark' ? 'dark' : null);
        try { localStorage.setItem(THEME_KEY, theme); } catch (_) { /* noop */ }
    }

    function setDensity(density) {
        applyAttr('data-density', density === 'compact' ? 'compact' : null);
        try { localStorage.setItem(DENSITY_KEY, density); } catch (_) { /* noop */ }
    }

    function initThemeAndDensity() {
        var savedTheme;
        var savedDensity;
        try {
            savedTheme   = localStorage.getItem(THEME_KEY);
            savedDensity = localStorage.getItem(DENSITY_KEY);
        } catch (_) { /* noop */ }

        var theme   = savedTheme   || (prefersDark() ? 'dark' : 'light');
        var density = savedDensity || 'comfortable';

        setTheme(theme);
        setDensity(density);
    }

    /* ---------- expose globally ---------- */

    window.ThemeManager = {
        setTheme: setTheme,
        setDensity: setDensity,
        init: initThemeAndDensity
    };
})();
