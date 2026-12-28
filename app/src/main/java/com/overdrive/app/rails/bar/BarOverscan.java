package com.overdrive.app.rails.bar;

import android.graphics.Rect;
import android.view.Display;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * lv2-portrait2: display 0's overscan on a turned screen. Android 10 keeps the overscan in the panel's natural
 * orientation and turns it with the screen (the window manager's DisplayFrames), so on BYD's landscape panel turned
 * upright the natural bottom edge is a side. The band goes on the natural edge that is the screen's bottom as it
 * stands, and the bar's windows are placed from the turned insets.
 *
 * <p>Edges are indexed {@link #LEFT}, {@link #TOP}, {@link #RIGHT}, {@link #BOTTOM} (a rect's order); rotations are
 * Surface.ROTATION_0..ROTATION_270 (0..3).
 */
final class BarOverscan {
    static final int LEFT = 0;
    static final int TOP = 1;
    static final int RIGHT = 2;
    static final int BOTTOM = 3;

    private BarOverscan() {}

    /**
     * The panel's natural edge that is {@code screenEdge} of the screen at {@code rotation}. Turning by 90° makes the
     * natural top the screen's left, the right its top, the bottom its right and the left its bottom (DisplayFrames).
     */
    static int naturalEdge(int screenEdge, int rotation) {
        return (screenEdge + rotation) & 3;
    }

    /** {@code natural} (left, top, right, bottom) as the screen stands at {@code rotation}: what windows are laid out in. */
    @NonNull
    static int[] turned(@NonNull int[] natural, int rotation) {
        int[] out = new int[4];
        for (int edge = LEFT; edge <= BOTTOM; edge++) out[edge] = natural[naturalEdge(edge, rotation)];
        return out;
    }

    /** {@code natural} with {@code band} px more on the natural edge that is the screen's bottom at {@code rotation}. */
    @NonNull
    static int[] withBand(@NonNull int[] natural, int band, int rotation) {
        int[] out = natural.clone();
        out[naturalEdge(BOTTOM, rotation)] += Math.max(0, band);
        return out;
    }

    /**
     * lv2-cambar: the px of {@code applied} (display 0's overscan as last written) beyond {@code original}'s on the
     * natural edge that is the screen's bottom at {@code rotation}: what the band keeps from every app along the bottom
     * as the screen stands. A band written for a screen that has turned since (the write that would move it waiting for
     * BYD's camera view) lies along a side, none of it at the bottom.
     */
    static int bandAtBottom(@NonNull int[] applied, @NonNull int[] original, int rotation) {
        int edge = naturalEdge(BOTTOM, rotation);
        return Math.max(0, applied[edge] - original[edge]);
    }

    /** {@link #bandAtBottom(int[], int[], int)} for rects. */
    static int bandAtBottom(@NonNull Rect applied, @NonNull Rect original, int rotation) {
        return bandAtBottom(edges(applied), edges(original), rotation);
    }

    /** Display 0's rotation now (0 when it can't be read: the natural orientation, as before). */
    static int rotationOf(@Nullable Display display) {
        try {
            return display != null ? display.getRotation() & 3 : 0;
        } catch (Throwable unreadable) {
            return 0;
        }
    }

    /** {@link #turned(int[], int)} for a rect. */
    @NonNull
    static Rect turned(@NonNull Rect natural, int rotation) {
        return rect(turned(edges(natural), rotation));
    }

    /** {@link #withBand(int[], int, int)} for a rect. */
    @NonNull
    static Rect withBand(@NonNull Rect natural, int band, int rotation) {
        return rect(withBand(edges(natural), band, rotation));
    }

    private static int[] edges(Rect r) {
        return new int[] {r.left, r.top, r.right, r.bottom};
    }

    private static Rect rect(int[] e) {
        return new Rect(e[LEFT], e[TOP], e[RIGHT], e[BOTTOM]);
    }
}
