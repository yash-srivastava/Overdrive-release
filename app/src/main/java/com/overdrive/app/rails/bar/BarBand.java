package com.overdrive.app.rails.bar;

import com.overdrive.rails.bar.BarContract;

/**
 * slimband: how tall our band is with an app in front, and how much of display 0's bottom apps are kept out of for it.
 * Pure, for the JVM tests.
 *
 * <p>Android 10 takes a band kept with overscan off some apps more than once: it is in the window's bottom inset, and
 * the app's optional content roots (the platform's decor, AppCompat's own under it) each pad by the display's overscan
 * again once the app lays out under a system bar. Maps do, for their transparent status bar, as do edge-to-edge apps:
 * they ended two such bands above our bar. On a medium Glass bar, 116 px over BYD's 90, that is a black strip of
 * 2 × 26 px between the app and the bar.
 *
 * <p>So where BYD's own navigation bar fits under ours, nothing is kept with overscan: BYD's bar, parked along the
 * display's bottom, is what every app ends at, as at any navigation bar. Over an app our band is exactly that bar's
 * height, covering it and nothing of the app; over our home it is the launcher's own, taller one, and the home lays
 * itself out for the part of it that lies over its window ({@link BarContract#VERSION_SLIM_BAND}). One margin whatever
 * is in front also means that going from one to another writes nothing to display 0, and no app lays out twice.
 */
final class BarBand {
    private BarBand() {}

    /**
     * Whether nothing is kept beyond BYD's own bar: a launcher that lays its home out under the band and draws a compact
     * bar ({@code launcherVersion}, {@code compact}: BarSpec's), over a navigation bar of BYD's of a known height
     * ({@code bydBarPx}, 0 for none or another window) no taller than our band ({@code bandPx}).
     */
    static boolean slim(int launcherVersion, boolean compact, int bydBarPx, int bandPx) {
        return launcherVersion >= BarContract.VERSION_SLIM_BAND && compact && bydBarPx > 0 && bydBarPx <= bandPx;
    }

    /** Our band with an app in front, or our {@code home}: {@link #slim}, BYD's bar's height over an app. */
    static int over(boolean slim, boolean home, int bydBarPx, int bandPx) {
        return slim && !home ? bydBarPx : bandPx;
    }

    /**
     * What an app gives up at the bottom, {@link #slim}: BYD's bar's height and what the owner added for that app
     * ({@code offset}, {@link BarMargins}), at most a third of the display ({@code displayPx}, 0 unknown). An offset
     * below zero was given to an app to close that strip, which is gone: it would only put the app under our bar.
     */
    static int margin(int bydBarPx, int offset, int displayPx) {
        int most = displayPx > 0 ? Math.max(bydBarPx, displayPx / 3) : bydBarPx;
        return Math.min(bydBarPx + Math.max(0, offset), most);
    }

    /**
     * The band the home is told it has ({@code BarState.bandPx}) while our bar steps aside and what is in force stays
     * ({@code inForce} px kept from apps): {@link #slim}, the whole band it is laid out for, not the part kept.
     */
    static int told(boolean slim, int inForce, int bandPx) {
        return slim && inForce > 0 ? bandPx : inForce;
    }
}
