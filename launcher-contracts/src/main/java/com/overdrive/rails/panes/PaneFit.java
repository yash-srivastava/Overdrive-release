package com.overdrive.rails.panes;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * panefit: how a pane's app fits its pane. Core plans each pane's display with it (its size and density, from the
 * pane, the head unit and the app's shape); the launcher lays the display's layer into the pane and fills what the
 * layer leaves. Shared so both sides decide the same way. Pure: no Android calls.
 *
 * <ul>
 * <li>{@link #KIND_TABLET}: the pane's own pixels at a density just low enough that the short side is
 *     {@link #TABLET_SW_DP} dp (Android's tablet width, where apps switch to their wide layouts), never below
 *     {@link #READABLE_NUM}/{@link #READABLE_DEN} of the head unit's density: the app fills the pane.
 * <li>{@link #KIND_PHONE}: a portrait column a phone wide ({@link #PHONE_WIDTH_DP} dp, or 9:19.5 on a pane taller
 *     than a phone) and as tall as the pane, at the head unit's density, centred; the launcher fills the sides.
 * <li>{@link #KIND_SCALED}: the app's full-screen size (the head unit's app area; a phone column as tall as it for an
 *     app that can't resize and only runs portrait), scaled down into the pane; the launcher fills what it leaves.
 * <li>{@link #KIND_FILL}: the pane's pixels at the head unit's density, as every app that can resize had before.
 * </ul>
 *
 * Auto: an app that can't resize is scaled (Android keeps it at its first size on every display); one that asks for
 * the other orientation at run time gets a display of that shape; one that declares portrait only gets the phone
 * column; any other gets the tablet layout where that stays readable, else the phone column if it is a portrait app on
 * phones ({@link #SHAPE_PORTRAIT_FIRST}), else the pane as it is. On an upright head unit screen, a pane at least as
 * tall as it is wide is a portrait window already: Auto's phone column is then the whole pane, with no bands
 * ({@link #column}); the owner's Phone choice keeps today's phone shape.
 *
 * <p>panesize: the owner's Size for an app ({@link #SIZE_MIN} to {@link #SIZE_MAX} percent, {@link #SIZE_AUTO} by
 * default) scales the density its fit plans and nothing else ({@link Plan#sized}): the display keeps its pixels and
 * its place in the pane, so touches land where they did, and every fit, tile size and resize follows the percentage.
 * Below 100 an app draws its buttons, bars and text smaller and shows more of itself (a map more map).
 */
public final class PaneFit {
    private PaneFit() {}

    // ── Modes: the owner's choice for an app (PaneApp.fit, IRailsPanes.setFit, PaneState.fitMode) ──────────────────
    /** Not given: the pane keeps the fit it has (Auto for a new app). Also what core reports for a pre-panefit launcher. */
    public static final int MODE_UNSET = 0;
    public static final int MODE_AUTO = 1;
    public static final int MODE_TABLET = 2;
    public static final int MODE_PHONE = 3;
    public static final int MODE_SCALED = 4;

    // ── Kinds: what a pane's display is now (PaneState.fitKind) ────────────────────────────────────────────────────
    /** A core that doesn't plan fits (PaneState from before panefit). */
    public static final int KIND_UNKNOWN = -1;
    public static final int KIND_FILL = 0;
    public static final int KIND_TABLET = 1;
    public static final int KIND_PHONE = 2;
    public static final int KIND_SCALED = 3;

    // ── Shapes: what an app is like (PaneState.fitShape) ───────────────────────────────────────────────────────────
    /** Android runs it in size compatibility mode: it keeps the size it first got, on every display. */
    public static final int SHAPE_SIZE_COMPAT = 1;
    /** Its activity declares portrait only. */
    public static final int SHAPE_PORTRAIT = 2;
    /** Its activity declares landscape only. */
    public static final int SHAPE_LANDSCAPE = 4;
    /**
     * A portrait app on phones that turns itself portrait at run time below the tablet width, so its manifest doesn't
     * say: in a short landscape window its phone layout comes out cramped or cut ({@link #tuned}).
     */
    public static final int SHAPE_PORTRAIT_FIRST = 8;
    /** It sizes itself for panes at the head unit's density (OverDrive Map): Auto leaves it the pane as it is. */
    public static final int SHAPE_FILLS_PANE = 16;
    /** A phone projection receiver: core gives it the head unit's real size, whatever the fit. */
    public static final int SHAPE_PROJECTION = 32;
    /**
     * It asked for portrait at run time and Android turned its landscape display for it (Android 10 then letterboxes
     * it, black around it): Auto gives it the phone column.
     */
    public static final int SHAPE_ASKS_PORTRAIT = 64;
    /** It asked for landscape at run time in a portrait display (a video going full screen): Auto gives it the pane. */
    public static final int SHAPE_ASKS_LANDSCAPE = 128;
    /** What the app asks for at run time, as opposed to what it declares. */
    public static final int SHAPE_ASKS = SHAPE_ASKS_PORTRAIT | SHAPE_ASKS_LANDSCAPE;

    /** Android's tablet width (sw600dp): apps switch to their wide layouts from here. */
    public static final int TABLET_SW_DP = 600;
    /** The tablet layout never costs more than a fifth of the head unit's text and touch size: 4/5 at least. */
    public static final int READABLE_NUM = 4;
    public static final int READABLE_DEN = 5;
    /**
     * The phone column's width: what most Android phones report and phone layouts are drawn for. A 9:19.5 column as
     * tall as the usual panes (523 to 629 dp on a 1920x1080 head unit at 240 dpi) would be 241 to 290 dp wide, under
     * the 320 dp Android's smallest phones have, where phone layouts truncate and overlap.
     */
    public static final int PHONE_WIDTH_DP = 360;
    /** Today's phones (9:19.5), for a pane taller than a phone is: the column keeps their shape. */
    public static final float PHONE_ASPECT = 9f / 19.5f;
    /** The lowest density a pane display takes ({@link PanesContract#validSize}). */
    public static final int MIN_DPI = 72;
    /** The highest density a pane display takes ({@link PanesContract#validSize}). */
    public static final int MAX_DPI = 640;

    // ── panesize: the owner's Size for an app in percent (PaneApp.size, IRailsPanes.setSize, PaneState.sizePercent) ─
    /** Not given: the pane keeps the size it has (Auto for a new app); also what a core before panesize reports. */
    public static final int SIZE_UNSET = 0;
    /** The density the app's fit plans, as before panesize. */
    public static final int SIZE_AUTO = 100;
    public static final int SIZE_MIN = 50;
    public static final int SIZE_MAX = 150;

    /** Where a pane's display sits in it: {@link #width} by {@link #height} at {@link #densityDpi}, scaled and placed. */
    public static final class Plan {
        public final int kind;
        public final int width;
        public final int height;
        public final int densityDpi;
        /** The layer's uniform scale into the pane (1 or less). */
        public final float scale;
        /** The layer's top-left corner in the pane's pixels, once scaled: the bands are what it leaves. */
        public final float left;
        public final float top;
        /** Tablet only: the short side reached {@link #TABLET_SW_DP} dp within the readable density (its fit's). */
        public final boolean readable;
        /** panesize: the owner's Size the density was scaled by, in percent ({@link #SIZE_AUTO}: the fit's own). */
        public final int size;
        /** panesize: the density the fit planned, before the owner's Size. */
        private final int fitDpi;

        Plan(int kind, int width, int height, int densityDpi, float scale, float left, float top, boolean readable) {
            this(kind, width, height, densityDpi, scale, left, top, readable, SIZE_AUTO, densityDpi);
        }

        private Plan(int kind, int width, int height, int densityDpi, float scale, float left, float top,
                boolean readable, int size, int fitDpi) {
            this.kind = kind;
            this.width = width;
            this.height = height;
            this.densityDpi = densityDpi;
            this.scale = scale;
            this.left = left;
            this.top = top;
            this.readable = readable;
            this.size = size;
            this.fitDpi = fitDpi;
        }

        /**
         * panesize: this plan at the owner's Size of {@code percent} (Auto for a size nobody can choose): the same
         * display and place in the pane at the fit's density scaled by it ({@link #sizedDpi}). This plan itself when
         * that is its size already.
         */
        @NonNull
        public Plan sized(int percent) {
            int p = sizeChoosable(percent) ? percent : SIZE_AUTO;
            if (p == size) return this;
            return new Plan(kind, width, height, sizedDpi(fitDpi, p), scale, left, top, readable, p, fitDpi);
        }

        /** The layer's width in the pane once scaled. */
        public float shownWidth() {
            return width * scale;
        }

        public float shownHeight() {
            return height * scale;
        }

        /** Whether the layer leaves part of a {@code paneW} by {@code paneH} pane uncovered (bands). */
        public boolean bands(int paneW, int paneH) {
            return left >= 0.5f || top >= 0.5f || shownWidth() < paneW - 0.5f || shownHeight() < paneH - 0.5f;
        }

        @NonNull
        @Override
        public String toString() {
            return kindName(kind) + " " + width + "x" + height + "@" + densityDpi
                    + (scale < 1f ? String.format(java.util.Locale.ROOT, " x%.3f", scale) : "")
                    + (left >= 0.5f || top >= 0.5f ? " at " + Math.round(left) + "," + Math.round(top) : "")
                    + (kind == KIND_TABLET && !readable ? " (not wide enough for tablet layouts)" : "")
                    + (size != SIZE_AUTO ? " at " + sizeName(size) : "");
        }
    }

    /**
     * The plan for an app of {@code shape} in a {@code paneW} by {@code paneH} pane at {@code dpi} (the head unit's
     * density, as the launcher asks), on a head unit whose app area is {@code headW} by {@code headH} at
     * {@code headDpi} (0 when unknown: what needs it fills the pane instead), for the owner's {@code mode}.
     */
    @NonNull
    public static Plan plan(int paneW, int paneH, int dpi, int headW, int headH, int headDpi, int shape, int mode) {
        // Android keeps an app that can't resize at the size it first got, also full screen: the head unit's.
        if ((shape & SHAPE_SIZE_COMPAT) != 0) return scaled(paneW, paneH, dpi, headW, headH, headDpi, shape);
        switch (mode) {
            case MODE_TABLET:
                return tablet(paneW, paneH, dpi);
            case MODE_PHONE:
                return phone(paneW, paneH, dpi);
            case MODE_SCALED:
                return scaled(paneW, paneH, dpi, headW, headH, headDpi, shape);
            default:
                return auto(paneW, paneH, dpi, shape, upright(headW, headH, headDpi));
        }
    }

    /**
     * panesize: {@link #plan} at the owner's Size for the app, {@code size} percent: its density scaled
     * ({@link Plan#sized}), except for an app that can't take a new density ({@link #sizes}).
     */
    @NonNull
    public static Plan plan(int paneW, int paneH, int dpi, int headW, int headH, int headDpi, int shape, int mode,
            int size) {
        Plan p = plan(paneW, paneH, dpi, headW, headH, headDpi, shape, mode);
        return sizes(shape) ? p.sized(size) : p;
    }

    /**
     * The plan before panefit, for a launcher that doesn't lay layers out by their fit: an app that can't resize at
     * the head unit's app size, any other at the pane's.
     */
    @NonNull
    public static Plan legacy(int paneW, int paneH, int dpi, int headW, int headH, int headDpi, int shape) {
        if ((shape & SHAPE_SIZE_COMPAT) != 0 && valid(headW, headH, headDpi)) {
            return place(KIND_SCALED, paneW, paneH, headW, headH, headDpi);
        }
        return fill(paneW, paneH, dpi);
    }

    @NonNull
    static Plan auto(int paneW, int paneH, int dpi, int shape) {
        return auto(paneW, paneH, dpi, shape, false);
    }

    /** {@link #auto}, on a head unit screen that is {@code uprightScreen} (taller than wide, as the Seal's turned one). */
    @NonNull
    static Plan auto(int paneW, int paneH, int dpi, int shape, boolean uprightScreen) {
        // What it asks for now wins over what it declares or is known for
        if ((shape & SHAPE_ASKS_PORTRAIT) != 0) return column(paneW, paneH, dpi, uprightScreen);
        if ((shape & SHAPE_ASKS_LANDSCAPE) != 0) {
            Plan t = tablet(paneW, paneH, dpi);
            return t.readable ? t : fill(paneW, paneH, dpi);
        }
        if ((shape & SHAPE_FILLS_PANE) != 0) return fill(paneW, paneH, dpi);
        // It turns portrait whatever its window (Android 10 lays it out in a landscape one anyway; 12 letterboxes it)
        if ((shape & SHAPE_PORTRAIT) != 0) return column(paneW, paneH, dpi, uprightScreen);
        Plan t = tablet(paneW, paneH, dpi);
        if (t.readable) return t;
        if ((shape & SHAPE_PORTRAIT_FIRST) != 0) return column(paneW, paneH, dpi, uprightScreen);
        return fill(paneW, paneH, dpi);
    }

    /**
     * Auto's phone column: on an upright screen a pane at least as tall as it is wide is a portrait window already, so
     * its app gets all of it (no bands left and right); anywhere else the {@link #phone} column.
     */
    @NonNull
    static Plan column(int paneW, int paneH, int dpi, boolean uprightScreen) {
        if (uprightScreen && paneH >= paneW) return new Plan(KIND_PHONE, paneW, paneH, dpi, 1f, 0f, 0f, false);
        return phone(paneW, paneH, dpi);
    }

    /** Whether the head unit's app area {@code w} by {@code h} at {@code dpi} is upright (taller than wide); false when unknown. */
    static boolean upright(int w, int h, int dpi) {
        return valid(w, h, dpi) && h > w;
    }

    /**
     * What an app asks for when Android turned its display ({@code turned}: rotation 90 or 270) while the display was
     * planned {@code portrait} or not: the other orientation, as {@link #SHAPE_ASKS}'s bit; 0 when not turned.
     */
    public static int asks(boolean turned, boolean portrait) {
        if (!turned) return 0;
        return portrait ? SHAPE_ASKS_LANDSCAPE : SHAPE_ASKS_PORTRAIT;
    }

    /** The pane's pixels at the head unit's density. */
    @NonNull
    static Plan fill(int paneW, int paneH, int dpi) {
        return new Plan(KIND_FILL, paneW, paneH, dpi, 1f, 0f, 0f, false);
    }

    /**
     * The pane's pixels at the highest density whose short side is {@link #TABLET_SW_DP} dp: the head unit's when it
     * is wide enough already, never under the readable floor (then not {@link Plan#readable}, at the floor: the most
     * room that stays readable).
     */
    @NonNull
    static Plan tablet(int paneW, int paneH, int dpi) {
        int side = Math.min(paneW, paneH);
        int d = dpi;
        if (swDp(side, dpi) < TABLET_SW_DP) {
            d = (int) ((long) side * 160L / TABLET_SW_DP);
            while (d > MIN_DPI && swDp(side, d) < TABLET_SW_DP) d--;
        }
        int floor = readableFloor(dpi);
        boolean readable = d >= floor && swDp(side, d) >= TABLET_SW_DP;
        if (!readable) d = floor;
        return new Plan(KIND_TABLET, paneW, paneH, Math.min(d, dpi), 1f, 0f, 0f, readable);
    }

    /**
     * A portrait column as tall as the pane at the head unit's density, {@link #PHONE_WIDTH_DP} dp wide (wider on a
     * pane taller than a phone, at {@link #PHONE_ASPECT}), never wider than tall or than the pane, centred. A pane
     * narrower than that is the column already.
     */
    @NonNull
    static Plan phone(int paneW, int paneH, int dpi) {
        int w = Math.min(phoneWidth(paneH, dpi), paneW);
        if (w >= paneW) return new Plan(KIND_PHONE, paneW, paneH, dpi, 1f, 0f, 0f, false);
        return new Plan(KIND_PHONE, w, paneH, dpi, 1f, (paneW - w) / 2, 0f, false);
    }

    /**
     * The app's full-screen size scaled into the pane: the head unit's app area, or upright for an app that can't
     * resize and only runs portrait. Android runs such an app turned to fit a landscape display, inside a letterbox
     * of its own, which then scaled into a pane left it at about a quarter of its size; a phone column as tall as the
     * head unit's app area is what it shows full screen anyway, centred, without that letterbox.
     */
    @NonNull
    static Plan scaled(int paneW, int paneH, int dpi, int headW, int headH, int headDpi, int shape) {
        if (!valid(headW, headH, headDpi)) return fill(paneW, paneH, dpi);
        int w = headW;
        int h = headH;
        boolean upright = (shape & SHAPE_SIZE_COMPAT) != 0 && (shape & SHAPE_PORTRAIT) != 0 && headW > headH;
        if (upright) w = Math.min(phoneWidth(headH, headDpi), headW);
        return place(KIND_SCALED, paneW, paneH, w, h, headDpi);
    }

    /** A {@code w} by {@code h} layer scaled down (never up) to fit the pane, centred. */
    @NonNull
    private static Plan place(int kind, int paneW, int paneH, int w, int h, int dpi) {
        float k = Math.min(1f, Math.min(paneW / (float) w, paneH / (float) h));
        // never a hair outside the pane: the side that meets it can come out a few millionths over
        return new Plan(kind, w, h, dpi, k, Math.max(0f, (paneW - w * k) / 2f), Math.max(0f, (paneH - h * k) / 2f), false);
    }

    /** The phone column's width in pixels for a pane {@code h} pixels tall at {@code dpi}: portrait (or square) at most. */
    static int phoneWidth(int h, int dpi) {
        int byWidth = pxAtLeast(PHONE_WIDTH_DP, dpi);
        int byAspect = Math.round(h * PHONE_ASPECT);
        return Math.max(64, Math.min(Math.max(byWidth, byAspect), h));
    }

    /** The lowest density the tablet layout may take: {@link #READABLE_NUM}/{@link #READABLE_DEN} of {@code dpi}, rounded up. */
    static int readableFloor(int dpi) {
        return Math.max(MIN_DPI, (dpi * READABLE_NUM + READABLE_DEN - 1) / READABLE_DEN);
    }

    /** Android's dp for {@code px} pixels at {@code dpi}, as its configuration truncates them ({@code (int) (px / density)}). */
    public static int swDp(int px, int dpi) {
        if (dpi <= 0) return 0;
        float density = dpi * (1.0f / 160);
        return (int) (px / density);
    }

    /** The fewest pixels that Android counts as at least {@code dp} dp at {@code dpi}. */
    static int pxAtLeast(int dp, int dpi) {
        int px = (int) Math.ceil(dp * (double) dpi / 160d);
        while (swDp(px, dpi) < dp) px++;
        return px;
    }

    private static boolean valid(int w, int h, int dpi) {
        return PanesContract.validSize(w, h, dpi);
    }

    /** Whether {@code mode} is one the owner can choose. */
    public static boolean choosable(int mode) {
        return mode == MODE_AUTO || mode == MODE_TABLET || mode == MODE_PHONE || mode == MODE_SCALED;
    }

    /** panesize: whether {@code percent} is a Size the owner can choose ({@link #SIZE_MIN} to {@link #SIZE_MAX}). */
    public static boolean sizeChoosable(int percent) {
        return percent >= SIZE_MIN && percent <= SIZE_MAX;
    }

    /**
     * panesize: {@code dpi} at the owner's Size of {@code percent}, rounded, within the densities a pane display takes
     * ({@link #MIN_DPI} to {@link #MAX_DPI}); {@code dpi} itself for a size nobody can choose.
     */
    public static int sizedDpi(int dpi, int percent) {
        if (!sizeChoosable(percent) || percent == SIZE_AUTO) return dpi;
        int d = (int) (((long) dpi * percent + 50L) / 100L);
        return Math.max(MIN_DPI, Math.min(MAX_DPI, d));
    }

    /**
     * panesize: whether an app of {@code shape} takes the owner's Size: not one Android runs in size compatibility
     * mode, which keeps the configuration (its density too) it started with on every display.
     */
    public static boolean sizes(int shape) {
        return (shape & SHAPE_SIZE_COMPAT) == 0;
    }

    /** The shape an activity's declared {@code screenOrientation} ({@code ActivityInfo.SCREEN_ORIENTATION_*}) gives. */
    public static int orientationShape(int screenOrientation) {
        switch (screenOrientation) {
            case 1: // PORTRAIT
            case 7: // SENSOR_PORTRAIT
            case 9: // REVERSE_PORTRAIT
            case 12: // USER_PORTRAIT
                return SHAPE_PORTRAIT;
            case 0: // LANDSCAPE
            case 6: // SENSOR_LANDSCAPE
            case 8: // REVERSE_LANDSCAPE
            case 11: // USER_LANDSCAPE
                return SHAPE_LANDSCAPE;
            default:
                return 0;
        }
    }

    /**
     * What panefit knows of an app beyond its manifest. The big music and audiobook apps are portrait apps on phones
     * (they turn portrait at run time below the tablet width) with tablet layouts that suit a landscape pane; OverDrive
     * Map sizes itself for panes.
     */
    public static int tuned(@Nullable String pkg) {
        if (pkg == null) return 0;
        switch (pkg) {
            case "com.spotify.music":
            case "com.apple.android.music":
            case "com.google.android.apps.youtube.music":
            case "com.amazon.mp3":
            case "deezer.android.app":
            case "com.aspiro.tidal":
            case "com.audible.application":
                return SHAPE_PORTRAIT_FIRST;
            case PanesContract.APP_OVERDRIVE_MAP:
                return SHAPE_FILLS_PANE;
            default:
                return 0;
        }
    }

    /** A short English name of a kind, for logs. */
    @NonNull
    public static String kindName(int kind) {
        switch (kind) {
            case KIND_FILL: return "fill";
            case KIND_TABLET: return "tablet";
            case KIND_PHONE: return "phone";
            case KIND_SCALED: return "scaled";
            case KIND_UNKNOWN: return "unknown";
            default: return "kind-" + kind;
        }
    }

    /** A short English name of a mode, for logs. */
    @NonNull
    public static String modeName(int mode) {
        switch (mode) {
            case MODE_UNSET: return "unset";
            case MODE_AUTO: return "auto";
            case MODE_TABLET: return "tablet";
            case MODE_PHONE: return "phone";
            case MODE_SCALED: return "scaled";
            default: return "mode-" + mode;
        }
    }

    /** panesize: a Size for logs: "auto", "unset", or the percentage ("70%"). */
    @NonNull
    public static String sizeName(int percent) {
        if (percent == SIZE_AUTO) return "auto";
        if (percent == SIZE_UNSET) return "unset";
        return percent + "%";
    }
}
