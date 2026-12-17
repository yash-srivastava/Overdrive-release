package com.overdrive.app.rails.bar;

import com.overdrive.rails.bar.BarContract;

/**
 * fewer-layers: core's side of one band surface's layer, as the launcher asks for it ({@code IRailsBar.setLayer}). Our
 * bands sit exactly over BYD's status and navigation bars; while the launcher paints every pixel of a band opaque, its
 * layer is made opaque together with the first such frame, and SurfaceFlinger leaves out what lies under it (two of the
 * head unit's six hardware layers, and a full client composition once more than six are on screen). Anything
 * see-through waits for the layer to be translucent again.
 *
 * <p>A resize is the one change the launcher can't see coming: from the moment core asks for a new window size until
 * the launcher has heard it, frames it draws for the old size may land in buffers of the new one, with see-through
 * rows. So the layer goes translucent first and stays so while the resize is under way ({@link #showing}); once the
 * surface has its new size and the launcher has been told ({@link #resized}), the epoch moves on, the launcher hears it,
 * and only an ask made since may make the layer opaque. Pure: {@link BarWindows} applies what it decides. Each surface
 * generation starts translucent at epoch 0. Window thread only.
 */
final class BarLayer {
    /** {@link #ask}'s answer when the layer stays as it is. */
    static final int KEEP = -1;
    /** {@link #showing} and {@link #resized}: the layer must go translucent now. */
    static final int CLEAR = 1;
    /** {@link #showing} and {@link #resized}: the launcher must hear the layer's new epoch, unasked. */
    static final int NOTIFY = 2;

    private int mode = BarContract.LAYER_TRANSLUCENT;
    private int epoch;
    /** A resize is under way: no opaque layer until it has landed. */
    private boolean blocked;
    /** The surface's size as the launcher was last told it. */
    private int width;
    private int height;

    BarLayer(int width, int height) {
        this.width = width;
        this.height = height;
    }

    int mode() {
        return mode;
    }

    int epoch() {
        return epoch;
    }

    boolean blocked() {
        return blocked;
    }

    /**
     * The launcher asks for {@code ask} (BarContract.LAYER_*) at its {@code askEpoch}, opaque from {@code frame}. Returns
     * the mode to put in force now (LAYER_OPAQUE together with that frame), or {@link #KEEP}: the layer already is so,
     * or an opaque ask is refused (a resize is under way, the ask was made before the last one landed, or it names no
     * frame), or the mode is unknown. {@link #mode} is the answer either way.
     */
    int ask(int askEpoch, int ask, long frame) {
        if (ask == BarContract.LAYER_TRANSLUCENT) {
            if (mode == BarContract.LAYER_TRANSLUCENT) return KEEP;
            mode = BarContract.LAYER_TRANSLUCENT;
            return mode;
        }
        if (ask != BarContract.LAYER_OPAQUE || blocked || askEpoch != epoch || frame <= 0L) return KEEP;
        if (mode == BarContract.LAYER_OPAQUE) return KEEP;
        mode = BarContract.LAYER_OPAQUE;
        return mode;
    }

    /** The mode {@link #ask} put in force could not be applied: the layer is still as it was before. */
    void failed(int was) {
        mode = was;
    }

    /**
     * Core asks the window for {@code w} x {@code h}: a size other than the surface's blocks the layer (translucent
     * now, {@link #CLEAR}, if it was opaque); the surface's own size takes back a resize under way ({@link #NOTIFY}).
     * Returns what to do, or 0.
     */
    int showing(int w, int h) {
        if (w != width || h != height) return block();
        return unblock();
    }

    /**
     * The surface is {@code w} x {@code h} now, and the launcher was just told: a resize under way has landed
     * ({@link #NOTIFY}). A size change core didn't start does the same, translucent first ({@link #CLEAR}) if the layer
     * was opaque. Returns what to do, or 0.
     */
    int resized(int w, int h) {
        boolean changed = w != width || h != height;
        width = w;
        height = h;
        int todo = changed && !blocked ? block() : 0;
        return todo | unblock();
    }

    /**
     * The renderer changed (or went): translucent at epoch 0, as a new surface is, which is what the next renderer takes
     * every surface for; a resize under way stays so. True when the layer must go translucent now.
     */
    boolean renderer() {
        epoch = 0;
        if (mode == BarContract.LAYER_TRANSLUCENT) return false;
        mode = BarContract.LAYER_TRANSLUCENT;
        return true;
    }

    private int block() {
        blocked = true;
        if (mode == BarContract.LAYER_TRANSLUCENT) return 0;
        mode = BarContract.LAYER_TRANSLUCENT;
        return CLEAR;
    }

    /** The epoch moves on, so an opaque ask made before is refused; the launcher hears the new one. */
    private int unblock() {
        if (!blocked) return 0;
        blocked = false;
        epoch++;
        return NOTIFY;
    }
}
