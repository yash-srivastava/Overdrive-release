package com.overdrive.rails.bar;

import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import com.overdrive.rails.bar.BarApps;
import com.overdrive.rails.bar.BarState;

/** Core to the attached bar renderer, one way. Calls arrive in the order core made them. */
oneway interface IBarCallback {
    /**
     * Render surface (BarContract.SURFACE_BAR or SURFACE_SHEET) at width x height px. generation counts this surface's
     * lives: the same generation again only resizes it. Draw at once; report the first frame with IRailsBar.drawn.
     */
    void onSurface(int surface, int generation, in Surface target, int width, int height, int densityDpi);

    /** Stop drawing into surface of generation, and release it: it is going away. */
    void onSurfaceGone(int surface, int generation);

    /** A touch on surface, in its pixels. Core sends what its input queue batched: one event per input frame. */
    void onTouch(int surface, in MotionEvent event);

    /** A key the expanded surface received while it had focus (Back, for one). */
    void onKey(int surface, in KeyEvent event);

    /** The app in front on display 0, and the ones running. */
    void onApps(in BarApps apps);

    /** The bar's phase, BYD's bar, the band, auto-hide or the platform changed. */
    void onState(in BarState state);

    /** Core's watchdog: answer with IRailsBar.pong(token) from the main thread. */
    void onPing(long token);

    /** A launch or launchSelf finished with BarContract.LAUNCH_*. */
    void onLaunchResult(int requestId, int status);

    /** Another renderer attached in this one's place (BarContract.DETACHED_*). */
    void onDetached(int reason);

    /**
     * From BarContract.VERSION_LAYER: surface's layer for its generation is mode (BarContract.LAYER_*) now, opaque from
     * the frame asked; seq is the IRailsBar.setLayer this answers, or 0 when core sends it unasked. epoch is core's
     * latest for the layer: it moves on once a resize core made has landed, unasked, after the onSurface with the new
     * size (the layer stays translucent while a resize is under way). BarContract.LAYER_EPOCH_NONE: this core can't
     * change layers on this head unit.
     */
    void onLayer(int surface, int generation, int epoch, int mode, int seq);
}
