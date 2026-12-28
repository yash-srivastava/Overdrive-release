package com.overdrive.rails.bar;

import com.overdrive.rails.bar.BarRepair;
import com.overdrive.rails.bar.BarSpec;
import com.overdrive.rails.bar.BarState;
import com.overdrive.rails.bar.IBarCallback;

/**
 * Core's system bar: the rails extension BarContract.EXTENSION. Core (the shell-UID daemon) owns the bar's windows at
 * the bottom of display 0, hides and restores BYD's bar, injects keys and starts apps. The launcher renders every pixel
 * into the surfaces core hands it, and handles the touches core forwards.
 *
 * Every call checks its caller with the rails' signer check first; a refused call does nothing and returns
 * BarContract.STATUS_REFUSED, or null. Calls are only ever appended, so mixed versions keep working.
 */
interface IRailsBar {
    /** BarContract.VERSION of this core. */
    int version();

    /**
     * Attaches the launcher's renderer with spec. There is one renderer: a new attach replaces the old one, which hears
     * onDetached. When spec enables the bar, its surfaces follow on callback.onSurface. Returns BarContract.STATUS_*.
     */
    int attach(IBarCallback callback, in BarSpec spec);

    /** Detaches callback. A bar it had up comes down and BYD's bar comes back. */
    oneway void detach(IBarCallback callback);

    /** Applies spec: enable or disable the bar, its band, BYD's bar, auto-hide. State follows on onState. */
    oneway void setSpec(IBarCallback callback, in BarSpec spec);

    /** Shows (true) or removes the expanded surface (BarContract.SURFACE_SHEET) over every app. */
    oneway void setExpanded(IBarCallback callback, boolean expanded);

    /**
     * While auto-hidden over a full-screen app: true brings the bar back over the app (an edge swipe), false lets it
     * slide away again once the launcher has drawn it gone.
     */
    oneway void setRevealed(IBarCallback callback, boolean revealed);

    /** A frame of surface's generation is on screen. The bar's first one lets core hide BYD's bar. */
    oneway void drawn(IBarCallback callback, int surface, int generation);

    /** Answers IBarCallback.onPing(token) from the launcher's main thread. */
    oneway void pong(IBarCallback callback, long token);

    /**
     * Injects BarContract.KEY_BACK, KEY_HOME or KEY_RECENTS on display 0. KEY_SCREEN_OFF turns the panel's backlight
     * off where BarState.screenOff says core can (from BarContract.VERSION 4; before, it put the head unit to sleep).
     */
    oneway void key(IBarCallback callback, int key);

    /** Starts packageName's launcher activity on display 0; the result follows on onLaunchResult(requestId, ...). */
    oneway void launch(IBarCallback callback, String packageName, int requestId);

    /**
     * Brings the caller's own home activity to display 0 with BarContract.ACTION_OPEN and extra
     * BarContract.EXTRA_OPEN = what (BarContract.OPEN_*), for the drawer, the bar editor or the climate panel.
     */
    oneway void launchSelf(IBarCallback callback, String what, int requestId);

    /** The bar, BYD's bar and the platform as core sees them now. Null when refused. */
    BarState state();

    /**
     * Repair BYD's bar: restores the journal's original values, then factory defaults for any bar setting that still
     * hides or squeezes the system bar. BarContract.REPAIR_* flags. Blocks for a few hundred milliseconds at most.
     */
    BarRepair repair(int flags);

    /**
     * Starts the main app on display 0 at page (one of its navigate_to names, such as "live"), as a launcher start
     * that brings it forward where it was otherwise; the result follows on onLaunchResult(requestId, ...). From
     * BarContract.VERSION 2: the launcher's bar opens the cameras and its car shortcuts' pages through core, which may
     * start activities while another app is in front.
     */
    oneway void launchCore(IBarCallback callback, String page, int requestId);

    /**
     * The renderer can't draw into surface (BarContract.SURFACE_*) of generation any more: its renderer dropped the
     * surface and taking it again kept failing. Core gives that window a new surface, without touching BYD's bar or
     * the band: onSurfaceGone for generation, then onSurface with the next one. Ignored for a surface that isn't shown,
     * for a generation that isn't the current one, and more often than once every few seconds. From
     * BarContract.VERSION 3.
     */
    oneway void renewSurface(IBarCallback callback, int surface, int generation);
    /**
     * From BarContract.VERSION_TOP_BAR: opens BYD's own pull-down panel, for a downward swipe that started at x (display
     * px) on the top band (BarContract.SURFACE_TOP). Core opens it through the status bar service, else replays the
     * swipe to BYD's status bar under the band; the band steps aside while the panel shows (onState: topAside).
     */
    oneway void openPullDown(IBarCallback callback, int x);

    /**
     * From BarContract.VERSION_LAYER: surface's layer (BarContract.SURFACE_BAR or SURFACE_TOP) for its generation.
     * LAYER_OPAQUE: every frame from frame on (one already queued: Surface.getNextFrameNumber() - 1) paints every pixel
     * of the surface's size, as last heard, opaque, until this renderer says otherwise; core makes the layer opaque
     * together with that frame, so SurfaceFlinger leaves out what lies under it. Refused while a resize is under way and
     * when epoch isn't core's latest (one landed since). LAYER_TRANSLUCENT: the next frames may have see-through parts;
     * core makes the layer translucent at once. Every call is answered on onLayer with its seq (count up from 1); draw a
     * see-through frame only once the answer to the latest call says translucent.
     */
    oneway void setLayer(IBarCallback callback, int surface, int generation, int epoch, int mode, long frame, int seq);
}
