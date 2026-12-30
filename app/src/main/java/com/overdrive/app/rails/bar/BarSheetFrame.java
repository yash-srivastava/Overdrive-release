package com.overdrive.app.rails.bar;

/**
 * portrait: the expanded sheet's frame ({@code BarContract.SURFACE_SHEET}): the whole display, placed from the display
 * less its overscan as the screen stands. It was shown once, as it opened, and kept that frame while it stayed open: on
 * a screen turned upright the launcher's panel stayed landscape, cut off at the side, its scrim short of the bottom and
 * the app below taking the touches there. Shown again whenever the display's size or that origin changes while it is
 * open, the sheet's surface turns with the screen as the band's does, and the launcher lays its panel out for it at
 * once. State thread. Pure, for the tests.
 */
final class BarSheetFrame {
    private boolean open;
    private int width;
    private int height;
    private int originX;
    private int originY;

    /** The sheet opens over a {@code w}×{@code h} display placed from ({@code x}, {@code y}). */
    void opened(int w, int h, int x, int y) {
        open = true;
        set(w, h, x, y);
    }

    /** It closed: nothing to follow until it opens again. */
    void closed() {
        open = false;
    }

    /**
     * The display is {@code w}×{@code h} and the bar's windows are placed from ({@code x}, {@code y}) now: true when
     * the open sheet must be shown again over it (the screen turned, the display changed size, or a BYD bar write moved
     * the origin), which is then what it shows. False while closed, and when nothing changed.
     */
    boolean follow(int w, int h, int x, int y) {
        if (!open || (w == width && h == height && x == originX && y == originY)) return false;
        set(w, h, x, y);
        return true;
    }

    private void set(int w, int h, int x, int y) {
        width = w;
        height = h;
        originX = x;
        originY = y;
    }
}
