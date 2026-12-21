package com.overdrive.rails.panes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * panefit: the planner for every mode, on the launcher's real panes (1920x1080 head unit at 240 dpi: Glass and Clear
 * presets, split screen, the floating pane, the smallest and the narrowest grid panes) and for every app shape.
 */
public class PaneFitTest {
    private static final int DPI = 240;
    /** BYD's app area on a 1920x1080 DiLink head unit (both bars off it). */
    private static final int HU_W = 1920;
    private static final int HU_H = 920;

    private static final int[][] LARGE = {
        {1065, 846}, // Glass Media
        {1038, 846}, // Glass Studio
        {1840, 846}, // a full-width 12x6 pane
        {1048, 784}, // Clear
        {995, 944}, // Clear map
        {1410, 840}, // Clear cards
        {915, 846}, // split screen half
    };
    private static final int[][] SMALL = {
        {755, 557}, // Glass Focus
        {1840, 557}, // a wide 4-row pane
        {446, 269}, // the smallest pane, 3x2
        {960, 600}, // the floating pane
    };
    private static final int[][] NARROW = {
        {446, 846}, // a tall 3-column pane
        {600, 846}, // a 4-column pane
    };
    private static final int[] SHAPES = {
        0,
        PaneFit.SHAPE_PORTRAIT,
        PaneFit.SHAPE_LANDSCAPE,
        PaneFit.SHAPE_PORTRAIT_FIRST,
        PaneFit.SHAPE_FILLS_PANE,
        PaneFit.SHAPE_SIZE_COMPAT,
        PaneFit.SHAPE_SIZE_COMPAT | PaneFit.SHAPE_PORTRAIT,
        PaneFit.SHAPE_SIZE_COMPAT | PaneFit.SHAPE_LANDSCAPE,
        PaneFit.SHAPE_ASKS_PORTRAIT,
        PaneFit.SHAPE_PORTRAIT_FIRST | PaneFit.SHAPE_ASKS_LANDSCAPE,
    };
    private static final int[] MODES = {PaneFit.MODE_AUTO, PaneFit.MODE_TABLET, PaneFit.MODE_PHONE, PaneFit.MODE_SCALED};

    private static PaneFit.Plan plan(int[] pane, int shape, int mode) {
        return PaneFit.plan(pane[0], pane[1], DPI, HU_W, HU_H, DPI, shape, mode);
    }

    private static int[][] all() {
        int[][] out = new int[LARGE.length + SMALL.length + NARROW.length][];
        int i = 0;
        for (int[] p : LARGE) out[i++] = p;
        for (int[] p : SMALL) out[i++] = p;
        for (int[] p : NARROW) out[i++] = p;
        return out;
    }

    private static String name(int[] pane) {
        return pane[0] + "x" + pane[1];
    }

    // ── Every plan ─────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void everyPlanIsADisplayCoreCanMakeAndFitsItsPane() {
        for (int[] pane : all()) {
            for (int shape : SHAPES) {
                for (int mode : MODES) {
                    PaneFit.Plan p = plan(pane, shape, mode);
                    String what = name(pane) + " shape " + shape + " mode " + mode + ": " + p;
                    assertTrue(what, PanesContract.validSize(p.width, p.height, p.densityDpi));
                    assertTrue(what, p.scale > 0f && p.scale <= 1f);
                    // the layer never reaches past its pane (it would show through the next pane's hole)
                    assertTrue(what, p.left >= 0f && p.top >= 0f);
                    assertTrue(what, p.left + p.shownWidth() <= pane[0] + 0.5f);
                    assertTrue(what, p.top + p.shownHeight() <= pane[1] + 0.5f);
                    // never a density above the head unit's: text and touch targets never grow past normal
                    assertTrue(what, p.densityDpi <= DPI);
                }
            }
        }
    }

    @Test
    public void anAppThatCantResizeIsScaledWhateverTheOwnersChoice() {
        // Android keeps it at the size it first got, on every display: only the head unit's keeps it right full screen
        for (int[] pane : all()) {
            for (int mode : MODES) {
                PaneFit.Plan p = plan(pane, PaneFit.SHAPE_SIZE_COMPAT, mode);
                assertEquals(name(pane), PaneFit.KIND_SCALED, p.kind);
                assertEquals(HU_W, p.width);
                assertEquals(HU_H, p.height);
                assertEquals(DPI, p.densityDpi);
            }
        }
    }

    // ── Tablet ─────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void tabletKeepsThePanesPixelsAndAspectWithNoBands() {
        for (int[] pane : all()) {
            PaneFit.Plan p = plan(pane, 0, PaneFit.MODE_TABLET);
            assertEquals(PaneFit.KIND_TABLET, p.kind);
            assertEquals(pane[0], p.width);
            assertEquals(pane[1], p.height);
            assertEquals(1f, p.scale, 0f);
            assertFalse(name(pane), p.bands(pane[0], pane[1]));
        }
    }

    @Test
    public void tabletReachesTheTabletWidthOnEveryLargePaneWithinTheReadableFloor() {
        for (int[] pane : LARGE) {
            PaneFit.Plan p = plan(pane, 0, PaneFit.MODE_TABLET);
            int side = Math.min(pane[0], pane[1]);
            assertTrue(name(pane) + " " + p, p.readable);
            assertTrue(name(pane) + " " + p, PaneFit.swDp(side, p.densityDpi) >= PaneFit.TABLET_SW_DP);
            assertTrue(name(pane) + " " + p, p.densityDpi * 5 >= DPI * 4);
            // the highest such density: one more and the short side drops under 600 dp (or it is the head unit's)
            assertTrue(name(pane) + " " + p, p.densityDpi == DPI
                    || PaneFit.swDp(side, p.densityDpi + 1) < PaneFit.TABLET_SW_DP);
        }
    }

    @Test
    public void tabletDensitiesOnTheRealPanes() {
        assertEquals("Media: 846 px is 601 dp at 225", 225, plan(LARGE[0], 0, PaneFit.MODE_TABLET).densityDpi);
        assertEquals(601, PaneFit.swDp(846, 225));
        assertEquals("Clear: 784 px is 600 dp at 209", 209, plan(LARGE[3], 0, PaneFit.MODE_TABLET).densityDpi);
        assertEquals("Clear map is 629 dp tall already", DPI, plan(LARGE[4], 0, PaneFit.MODE_TABLET).densityDpi);
        assertEquals("split half", 225, plan(LARGE[6], 0, PaneFit.MODE_TABLET).densityDpi);
    }

    @Test
    public void tabletOnASmallPaneStopsAtTheReadableFloor() {
        for (int[] pane : SMALL) {
            PaneFit.Plan p = plan(pane, 0, PaneFit.MODE_TABLET);
            assertFalse(name(pane) + " " + p, p.readable);
            assertEquals(name(pane), 192, p.densityDpi); // 4/5 of 240: the most room that stays readable
        }
        // the narrow panes' short side is their width: 446 px would need 118 dpi
        assertFalse(plan(NARROW[0], 0, PaneFit.MODE_TABLET).readable);
    }

    @Test
    public void readableFloorIsExactlyFourFifthsRoundedUp() {
        assertEquals(192, PaneFit.readableFloor(240));
        assertEquals(171, PaneFit.readableFloor(213));
        assertEquals(256, PaneFit.readableFloor(320));
        assertEquals(128, PaneFit.readableFloor(160));
        assertEquals(PaneFit.MIN_DPI, PaneFit.readableFloor(80));
    }

    @Test
    public void dpTruncateAsAndroidsConfigurationDoes() {
        assertEquals(600, PaneFit.swDp(900, 240));
        assertEquals(564, PaneFit.swDp(846, 240));
        assertEquals(600, PaneFit.swDp(784, 209));
        assertEquals(597, PaneFit.swDp(784, 210));
        assertEquals(0, PaneFit.swDp(846, 0));
        assertEquals(540, PaneFit.pxAtLeast(360, 240));
        // 360 dp at 213 dpi: 479 px would be 359 dp
        assertEquals(480, PaneFit.pxAtLeast(360, 213));
        assertTrue(PaneFit.swDp(PaneFit.pxAtLeast(360, 213), 213) >= 360);
    }

    // ── Phone ──────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void phoneIsAPortraitColumnAPhoneWideAsTallAsThePaneCentred() {
        for (int[] pane : all()) {
            PaneFit.Plan p = plan(pane, 0, PaneFit.MODE_PHONE);
            String what = name(pane) + " " + p;
            assertEquals(what, PaneFit.KIND_PHONE, p.kind);
            assertEquals(what, pane[1], p.height);
            assertEquals(what, DPI, p.densityDpi);
            assertEquals(what, 1f, p.scale, 0f);
            assertTrue(what, p.width <= pane[0]);
            assertTrue(what, p.width <= p.height); // portrait (or square, on the shortest panes)
            // centred: the two bands differ by a pixel at most
            float right = pane[0] - p.left - p.width;
            assertTrue(what, Math.abs(right - p.left) <= 1f);
            assertEquals(what, 0f, p.top, 0f);
            // a phone's width, unless the pane is narrower or shorter than one
            boolean limited = p.width == pane[0] || p.width == pane[1];
            assertTrue(what, limited || PaneFit.swDp(p.width, DPI) >= PaneFit.PHONE_WIDTH_DP);
        }
    }

    @Test
    public void phoneBandsOnTheRealPanes() {
        PaneFit.Plan media = plan(LARGE[0], 0, PaneFit.MODE_PHONE);
        assertEquals(540, media.width); // 360 dp: a 9:19.5 column 846 px tall would be 390 px, 260 dp
        assertEquals(262, Math.round(media.left)); // bands of 262 and 263 px
        PaneFit.Plan focus = plan(SMALL[0], 0, PaneFit.MODE_PHONE);
        assertEquals(540, focus.width);
        assertEquals(557, focus.height);
        assertEquals(107, Math.round(focus.left));
        // the smallest pane: a square, as tall as it is
        PaneFit.Plan tiny = plan(SMALL[2], 0, PaneFit.MODE_PHONE);
        assertEquals(269, tiny.width);
        assertEquals(269, tiny.height);
        // a pane narrower than a phone is the column already
        PaneFit.Plan tall = plan(NARROW[0], 0, PaneFit.MODE_PHONE);
        assertEquals(446, tall.width);
        assertFalse(tall.bands(446, 846));
    }

    @Test
    public void aPaneTallerThanAPhoneKeepsTheColumnAtTodaysPhoneShape() {
        // a portrait head unit's tall pane: 1000 dp tall at 240 dpi
        PaneFit.Plan p = PaneFit.plan(1080, 1500, DPI, 1080, 1800, DPI, 0, PaneFit.MODE_PHONE);
        assertEquals(Math.round(1500 * 9f / 19.5f), p.width);
        assertTrue(PaneFit.swDp(p.width, DPI) > PaneFit.PHONE_WIDTH_DP);
    }

    // ── Scaled ─────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void scaledIsTheHeadUnitsAppAreaScaledUniformlyAndCentred() {
        for (int[] pane : all()) {
            PaneFit.Plan p = plan(pane, 0, PaneFit.MODE_SCALED);
            String what = name(pane) + " " + p;
            assertEquals(what, PaneFit.KIND_SCALED, p.kind);
            assertEquals(what, HU_W, p.width);
            assertEquals(what, HU_H, p.height);
            assertEquals(what, Math.min(1f, Math.min(pane[0] / (float) HU_W, pane[1] / (float) HU_H)), p.scale, 1e-6f);
            // uniformly scaled: one side meets the pane, the other leaves equal bands
            assertTrue(what, Math.abs(p.shownWidth() - pane[0]) < 0.5f || Math.abs(p.shownHeight() - pane[1]) < 0.5f);
            assertEquals(what, (pane[0] - p.shownWidth()) / 2f, p.left, 0.01f);
            assertEquals(what, (pane[1] - p.shownHeight()) / 2f, p.top, 0.01f);
        }
        PaneFit.Plan media = plan(LARGE[0], 0, PaneFit.MODE_SCALED);
        assertEquals(1065f / 1920f, media.scale, 1e-6f);
        assertEquals(168, Math.round(media.top)); // bands of 168 px above and below
    }

    @Test
    public void aPortraitAppThatCantResizeRunsUprightAsTallAsTheHeadUnit() {
        PaneFit.Plan p = plan(LARGE[0], PaneFit.SHAPE_SIZE_COMPAT | PaneFit.SHAPE_PORTRAIT, PaneFit.MODE_AUTO);
        assertEquals(PaneFit.KIND_SCALED, p.kind);
        assertEquals(HU_H, p.height);
        assertEquals(540, p.width);
        // 0.92 of its full-screen size in the Media pane; turned to fit the landscape area it was 0.29
        assertEquals(846f / 920f, p.scale, 1e-6f);
        assertTrue(p.scale > 3f * (920f / 1920f) * (1065f / 1920f));
        // landscape-only, it keeps the landscape area
        assertEquals(HU_W, plan(LARGE[0], PaneFit.SHAPE_SIZE_COMPAT | PaneFit.SHAPE_LANDSCAPE, PaneFit.MODE_AUTO).width);
        // and an upright head unit's area is upright already
        PaneFit.Plan up = PaneFit.plan(1000, 800, DPI, 1080, 1800, DPI, PaneFit.SHAPE_SIZE_COMPAT | PaneFit.SHAPE_PORTRAIT,
                PaneFit.MODE_AUTO);
        assertEquals(1080, up.width);
    }

    @Test
    public void withoutTheHeadUnitsSizeScaledFillsThePane() {
        PaneFit.Plan p = PaneFit.plan(1065, 846, DPI, 0, 0, 0, PaneFit.SHAPE_SIZE_COMPAT, PaneFit.MODE_AUTO);
        assertEquals(PaneFit.KIND_FILL, p.kind);
        assertEquals(1065, p.width);
        assertEquals(DPI, p.densityDpi);
    }

    // ── Auto ───────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void autoGivesAResizableAppItsTabletLayoutWhereReadableElseThePane() {
        for (int[] pane : LARGE) assertEquals(name(pane), PaneFit.KIND_TABLET, plan(pane, 0, PaneFit.MODE_AUTO).kind);
        for (int[] pane : SMALL) assertEquals(name(pane), PaneFit.KIND_FILL, plan(pane, 0, PaneFit.MODE_AUTO).kind);
        for (int[] pane : NARROW) assertEquals(name(pane), PaneFit.KIND_FILL, plan(pane, 0, PaneFit.MODE_AUTO).kind);
        // a landscape-only app likewise
        assertEquals(PaneFit.KIND_TABLET, plan(LARGE[0], PaneFit.SHAPE_LANDSCAPE, PaneFit.MODE_AUTO).kind);
        assertEquals(PaneFit.KIND_FILL, plan(SMALL[0], PaneFit.SHAPE_LANDSCAPE, PaneFit.MODE_AUTO).kind);
    }

    @Test
    public void autoGivesAPortraitAppOnPhonesItsTabletLayoutWhereReadableElseThePhoneColumn() {
        for (int[] pane : LARGE) {
            assertEquals(name(pane), PaneFit.KIND_TABLET, plan(pane, PaneFit.SHAPE_PORTRAIT_FIRST, PaneFit.MODE_AUTO).kind);
        }
        for (int[] pane : SMALL) {
            assertEquals(name(pane), PaneFit.KIND_PHONE, plan(pane, PaneFit.SHAPE_PORTRAIT_FIRST, PaneFit.MODE_AUTO).kind);
        }
        for (int[] pane : NARROW) {
            assertEquals(name(pane), PaneFit.KIND_PHONE, plan(pane, PaneFit.SHAPE_PORTRAIT_FIRST, PaneFit.MODE_AUTO).kind);
        }
    }

    @Test
    public void autoGivesAnAppThatDeclaresPortraitThePhoneColumnEverywhere() {
        for (int[] pane : all()) {
            assertEquals(name(pane), PaneFit.KIND_PHONE, plan(pane, PaneFit.SHAPE_PORTRAIT, PaneFit.MODE_AUTO).kind);
        }
    }

    @Test
    public void autoLeavesAnAppThatSizesItselfForPanesThePane() {
        for (int[] pane : all()) {
            PaneFit.Plan p = plan(pane, PaneFit.SHAPE_FILLS_PANE, PaneFit.MODE_AUTO);
            assertEquals(name(pane), PaneFit.KIND_FILL, p.kind);
            assertEquals(DPI, p.densityDpi);
        }
        // the owner may still choose
        assertEquals(PaneFit.KIND_TABLET, plan(LARGE[0], PaneFit.SHAPE_FILLS_PANE, PaneFit.MODE_TABLET).kind);
    }

    @Test
    public void autoScalesAnAppThatCantResize() {
        for (int[] pane : all()) {
            assertEquals(name(pane), PaneFit.KIND_SCALED, plan(pane, PaneFit.SHAPE_SIZE_COMPAT, PaneFit.MODE_AUTO).kind);
        }
    }

    @Test
    public void autoFollowsWhatTheAppAsksForAtRunTime() {
        // a music app that turned its tablet-wide display upright gets the phone column, on every pane
        for (int[] pane : all()) {
            int shape = PaneFit.SHAPE_PORTRAIT_FIRST | PaneFit.SHAPE_ASKS_PORTRAIT;
            assertEquals(name(pane), PaneFit.KIND_PHONE, plan(pane, shape, PaneFit.MODE_AUTO).kind);
        }
        // its video going landscape in the phone column: the tablet layout where readable, else the pane as it is
        int video = PaneFit.SHAPE_PORTRAIT_FIRST | PaneFit.SHAPE_ASKS_LANDSCAPE;
        for (int[] pane : LARGE) assertEquals(name(pane), PaneFit.KIND_TABLET, plan(pane, video, PaneFit.MODE_AUTO).kind);
        for (int[] pane : SMALL) assertEquals(name(pane), PaneFit.KIND_FILL, plan(pane, video, PaneFit.MODE_AUTO).kind);
        // even one that declares portrait
        assertEquals(PaneFit.KIND_TABLET,
                plan(LARGE[0], PaneFit.SHAPE_PORTRAIT | PaneFit.SHAPE_ASKS_LANDSCAPE, PaneFit.MODE_AUTO).kind);
        // the owner's own choice stands
        assertEquals(PaneFit.KIND_TABLET, plan(LARGE[0], PaneFit.SHAPE_ASKS_PORTRAIT, PaneFit.MODE_TABLET).kind);
        assertEquals(PaneFit.KIND_PHONE, plan(LARGE[0], PaneFit.SHAPE_ASKS_LANDSCAPE, PaneFit.MODE_PHONE).kind);
        // and an app that can't resize keeps its one size
        assertEquals(PaneFit.KIND_SCALED,
                plan(LARGE[0], PaneFit.SHAPE_SIZE_COMPAT | PaneFit.SHAPE_ASKS_PORTRAIT, PaneFit.MODE_AUTO).kind);
    }

    @Test
    public void aTurnedDisplayAsksForTheOtherOrientation() {
        assertEquals(PaneFit.SHAPE_ASKS_PORTRAIT, PaneFit.asks(true, false));
        assertEquals(PaneFit.SHAPE_ASKS_LANDSCAPE, PaneFit.asks(true, true));
        assertEquals(0, PaneFit.asks(false, false));
        assertEquals(0, PaneFit.asks(false, true));
    }

    // ── Before panefit ─────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void legacyIsThePlanBeforePanefit() {
        for (int[] pane : all()) {
            for (int shape : SHAPES) {
                PaneFit.Plan p = PaneFit.legacy(pane[0], pane[1], DPI, HU_W, HU_H, DPI, shape);
                boolean compat = (shape & PaneFit.SHAPE_SIZE_COMPAT) != 0;
                assertEquals(compat ? HU_W : pane[0], p.width);
                assertEquals(compat ? HU_H : pane[1], p.height);
                assertEquals(DPI, p.densityDpi);
                assertEquals(compat ? PaneFit.KIND_SCALED : PaneFit.KIND_FILL, p.kind);
            }
        }
        // an unreadable head unit: the pane, as before
        assertEquals(1065, PaneFit.legacy(1065, 846, DPI, 0, 0, 0, PaneFit.SHAPE_SIZE_COMPAT).width);
    }

    // ── Shapes ─────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    public void declaredOrientationsMapToShapes() {
        int[] portrait = {1, 7, 9, 12};
        int[] landscape = {0, 6, 8, 11};
        int[] neither = {-1, 2, 3, 4, 5, 10, 13, 14};
        for (int o : portrait) assertEquals(o + "", PaneFit.SHAPE_PORTRAIT, PaneFit.orientationShape(o));
        for (int o : landscape) assertEquals(o + "", PaneFit.SHAPE_LANDSCAPE, PaneFit.orientationShape(o));
        for (int o : neither) assertEquals(o + "", 0, PaneFit.orientationShape(o));
    }

    @Test
    public void theBigMusicAppsArePortraitAppsOnPhonesAndOverDriveMapFillsItsPane() {
        String[] media = {"com.spotify.music", "com.apple.android.music", "com.google.android.apps.youtube.music",
            "com.amazon.mp3", "deezer.android.app", "com.aspiro.tidal", "com.audible.application"};
        for (String pkg : media) assertEquals(pkg, PaneFit.SHAPE_PORTRAIT_FIRST, PaneFit.tuned(pkg));
        assertEquals(PaneFit.SHAPE_FILLS_PANE, PaneFit.tuned(PanesContract.APP_OVERDRIVE_MAP));
        assertEquals(0, PaneFit.tuned("com.google.android.apps.maps"));
        assertEquals(0, PaneFit.tuned(null));
    }

    @Test
    public void onlyTheFourModesAreChoosable() {
        for (int mode : MODES) assertTrue(PaneFit.choosable(mode));
        assertFalse(PaneFit.choosable(PaneFit.MODE_UNSET));
        assertFalse(PaneFit.choosable(5));
        assertFalse(PaneFit.choosable(-1));
    }
    // ── An upright head unit screen ────────────────────────────────────────────────────────────────────────────────

    /** The Seal's turned screen: 1080x1920 with both bars off it. */
    private static final int UP_W = 1080;
    private static final int UP_H = 1690;
    /** The automatic portrait layout's pane once it takes every row (Glass's portrait frame: 56 px sides). */
    private static final int[] UPRIGHT_FULL = {968, 1684};
    /** The same pane when widgets keep the rows below it: wider than tall. */
    private static final int[] UPRIGHT_HALF = {968, 832};

    private static PaneFit.Plan upright(int[] pane, int shape, int mode) {
        return PaneFit.plan(pane[0], pane[1], DPI, UP_W, UP_H, DPI, shape, mode);
    }

    @Test
    public void autoOnAnUprightScreenGivesAPortraitAppAllOfAnUprightPane() {
        int[] shapes = {PaneFit.SHAPE_PORTRAIT, PaneFit.SHAPE_ASKS_PORTRAIT, PaneFit.SHAPE_PORTRAIT_FIRST | PaneFit.SHAPE_ASKS_PORTRAIT};
        for (int shape : shapes) {
            PaneFit.Plan p = upright(UPRIGHT_FULL, shape, PaneFit.MODE_AUTO);
            String what = shape + " " + p;
            assertEquals(what, PaneFit.KIND_PHONE, p.kind);
            assertEquals(what, UPRIGHT_FULL[0], p.width);
            assertEquals(what, UPRIGHT_FULL[1], p.height);
            assertEquals(what, DPI, p.densityDpi);
            assertFalse(what, p.bands(UPRIGHT_FULL[0], UPRIGHT_FULL[1])); // no blank strips left and right
        }
        // any other app keeps its tablet layout there (it already fills the pane)
        PaneFit.Plan any = upright(UPRIGHT_FULL, 0, PaneFit.MODE_AUTO);
        assertEquals(PaneFit.KIND_TABLET, any.kind);
        assertFalse(any.bands(UPRIGHT_FULL[0], UPRIGHT_FULL[1]));
    }

    @Test
    public void anUprightScreensWidePaneTheOwnersPhoneChoiceAndALandscapeScreenKeepTheColumn() {
        // a pane wider than tall (widgets below it) is no portrait window: the phone column, as before
        PaneFit.Plan wide = upright(UPRIGHT_HALF, PaneFit.SHAPE_PORTRAIT, PaneFit.MODE_AUTO);
        assertEquals(540, wide.width);
        assertTrue(wide.bands(UPRIGHT_HALF[0], UPRIGHT_HALF[1]));
        // the owner's own Phone choice keeps today's phone shape on the tall pane
        PaneFit.Plan chosen = upright(UPRIGHT_FULL, PaneFit.SHAPE_PORTRAIT, PaneFit.MODE_PHONE);
        assertEquals(Math.round(UPRIGHT_FULL[1] * PaneFit.PHONE_ASPECT), chosen.width);
        // a landscape screen is unchanged: its 4-column pane keeps the 540 px column
        PaneFit.Plan landscape = plan(NARROW[1], PaneFit.SHAPE_PORTRAIT, PaneFit.MODE_AUTO);
        assertEquals(540, landscape.width);
        assertTrue(landscape.bands(NARROW[1][0], NARROW[1][1]));
        // and an unknown head unit size counts as landscape
        assertEquals(540, PaneFit.plan(600, 846, DPI, 0, 0, 0, PaneFit.SHAPE_PORTRAIT, PaneFit.MODE_AUTO).width);
    }

    // ── panesize: the owner's Size ─────────────────────────────────────────────────────────────────────────────────

    private static final int[] SIZES = {50, 60, 70, 80, 90, 100, 110, 120, 130, 140, 150};

    private static PaneFit.Plan plan(int[] pane, int shape, int mode, int size) {
        return PaneFit.plan(pane[0], pane[1], DPI, HU_W, HU_H, DPI, shape, mode, size);
    }

    @Test
    public void autoSizeIsTodaysPlanExactly() {
        for (int[] pane : all()) {
            for (int shape : SHAPES) {
                for (int mode : MODES) {
                    PaneFit.Plan p = plan(pane, shape, mode);
                    assertEquals(PaneFit.SIZE_AUTO, p.size);
                    assertSame(p, p.sized(PaneFit.SIZE_AUTO));
                    // nothing chosen (an older launcher), or out of range, is Auto too
                    for (int odd : new int[] {PaneFit.SIZE_UNSET, -70, 49, 151, 1000}) assertSame(p, p.sized(odd));
                    String what = name(pane) + " shape " + shape + " mode " + mode;
                    PaneFit.Plan auto = plan(pane, shape, mode, PaneFit.SIZE_AUTO);
                    assertEquals(what, p.toString(), auto.toString());
                    assertEquals(what, p.densityDpi, auto.densityDpi);
                }
            }
        }
    }

    @Test
    public void aSizeScalesTheDensityAloneSoTouchesLandWhereTheyDid() {
        for (int[] pane : all()) {
            for (int shape : SHAPES) {
                for (int mode : MODES) {
                    PaneFit.Plan p = plan(pane, shape, mode);
                    for (int size : SIZES) {
                        PaneFit.Plan s = plan(pane, shape, mode, size);
                        String what = name(pane) + " shape " + shape + " mode " + mode + " at " + size + "%: " + s;
                        // the display's pixels and where they sit in the pane stay the fit's
                        assertEquals(what, p.kind, s.kind);
                        assertEquals(what, p.width, s.width);
                        assertEquals(what, p.height, s.height);
                        assertEquals(what, p.scale, s.scale, 0f);
                        assertEquals(what, p.left, s.left, 0f);
                        assertEquals(what, p.top, s.top, 0f);
                        int want = PaneFit.sizes(shape) ? PaneFit.sizedDpi(p.densityDpi, size) : p.densityDpi;
                        assertEquals(what, want, s.densityDpi);
                        assertTrue(what, PanesContract.validSize(s.width, s.height, s.densityDpi));
                    }
                }
            }
        }
    }

    @Test
    public void theReportedPaneAt70PercentGetsTheDensityThatLookedRight() {
        // a Seal's Glass Studio pane: Auto gives it the tablet layout at 225 dpi, where 160 looked right (about 70 %)
        PaneFit.Plan auto = plan(LARGE[1], 0, PaneFit.MODE_AUTO);
        assertEquals(PaneFit.KIND_TABLET, auto.kind);
        assertEquals(225, auto.densityDpi);
        PaneFit.Plan small = plan(LARGE[1], 0, PaneFit.MODE_AUTO, 70);
        assertEquals(158, small.densityDpi);
        assertEquals(70, small.size);
        assertEquals("tablet 1038x846@158 at 70%", small.toString());
    }

    @Test
    public void aSizeIsAPercentageSoItFollowsTheTileAsItResizes() {
        // each tile size gets its own fit's density, scaled by the same percentage
        for (int[] t : new int[][] {LARGE[1], LARGE[4], SMALL[0], SMALL[3], NARROW[1]}) {
            PaneFit.Plan base = plan(t, 0, PaneFit.MODE_AUTO);
            assertEquals(name(t), PaneFit.sizedDpi(base.densityDpi, 70), plan(t, 0, PaneFit.MODE_AUTO, 70).densityDpi);
            assertEquals(name(t), PaneFit.sizedDpi(base.densityDpi, 130),
                    plan(t, 0, PaneFit.MODE_AUTO, 130).densityDpi);
        }
    }

    @Test
    public void aNewSizeStartsFromTheFitsDensityNotTheLastSize() {
        PaneFit.Plan p = plan(LARGE[1], 0, PaneFit.MODE_AUTO);
        PaneFit.Plan s = p.sized(70);
        assertEquals(PaneFit.sizedDpi(p.densityDpi, 130), s.sized(130).densityDpi);
        assertEquals(p.densityDpi, s.sized(PaneFit.SIZE_AUTO).densityDpi);
        assertEquals(PaneFit.SIZE_AUTO, s.sized(PaneFit.SIZE_UNSET).size);
        assertSame(s, s.sized(70));
    }

    @Test
    public void theSizedDensityRoundsAndStaysWithinTheDisplayBounds() {
        assertEquals(240, PaneFit.sizedDpi(240, 100));
        assertEquals(158, PaneFit.sizedDpi(225, 70)); // 157.5
        assertEquals(120, PaneFit.sizedDpi(240, 50));
        assertEquals(360, PaneFit.sizedDpi(240, 150));
        assertEquals(PaneFit.MIN_DPI, PaneFit.sizedDpi(100, 50));
        assertEquals(PaneFit.MAX_DPI, PaneFit.sizedDpi(500, 150));
        assertEquals(640, PaneFit.MAX_DPI);
        assertTrue(PanesContract.validSize(64, 64, PaneFit.MAX_DPI));
        assertFalse(PanesContract.validSize(64, 64, PaneFit.MAX_DPI + 1));
        // a size nobody can choose leaves the density as it is
        assertEquals(225, PaneFit.sizedDpi(225, 49));
        assertEquals(225, PaneFit.sizedDpi(225, PaneFit.SIZE_UNSET));
    }

    @Test
    public void theOwnerChoosesFromFiftyToOneHundredAndFiftyPercent() {
        assertTrue(PaneFit.sizeChoosable(PaneFit.SIZE_MIN));
        assertTrue(PaneFit.sizeChoosable(PaneFit.SIZE_AUTO));
        assertTrue(PaneFit.sizeChoosable(PaneFit.SIZE_MAX));
        assertFalse(PaneFit.sizeChoosable(PaneFit.SIZE_UNSET));
        assertFalse(PaneFit.sizeChoosable(49));
        assertFalse(PaneFit.sizeChoosable(151));
        assertEquals(50, PaneFit.SIZE_MIN);
        assertEquals(150, PaneFit.SIZE_MAX);
        assertEquals("auto", PaneFit.sizeName(100));
        assertEquals("unset", PaneFit.sizeName(0));
        assertEquals("70%", PaneFit.sizeName(70));
    }

    @Test
    public void anAppThatCantResizeKeepsTheDensityAndroidGaveIt() {
        // Android keeps such an app at the configuration it started with: a new density would not reach it
        assertFalse(PaneFit.sizes(PaneFit.SHAPE_SIZE_COMPAT));
        assertFalse(PaneFit.sizes(PaneFit.SHAPE_SIZE_COMPAT | PaneFit.SHAPE_PORTRAIT));
        assertTrue(PaneFit.sizes(0));
        assertTrue(PaneFit.sizes(PaneFit.SHAPE_PORTRAIT | PaneFit.SHAPE_ASKS_LANDSCAPE));
        for (int[] pane : all()) {
            PaneFit.Plan p = plan(pane, PaneFit.SHAPE_SIZE_COMPAT, PaneFit.MODE_AUTO, 70);
            assertEquals(name(pane), DPI, p.densityDpi);
            assertEquals(name(pane), PaneFit.SIZE_AUTO, p.size);
        }
    }
}
