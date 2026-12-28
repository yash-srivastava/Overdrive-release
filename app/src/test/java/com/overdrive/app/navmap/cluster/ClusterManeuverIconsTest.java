package com.overdrive.app.navmap.cluster;

import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.*;

public class ClusterManeuverIconsTest {
    private static final int CLEAR = 0x00000000, WHITE = 0xffffffff, INK = 0xff000000;

    /** A left arrow whose mirror has a different picture. */
    private static int[] arrow(int width, int height, boolean mirror) {
        int[] pixels = new int[width * height];
        int cx = width / 2, cy = height / 2;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                long dx = x - cx, dy = y - cy;
                if (mirror) dx = -dx;
                // A shaft plus a head pointing left (−x).
                boolean shaft = Math.abs(dy) <= 1 && Math.abs(dx) <= width / 4;
                boolean head = dx < -width / 4 && dx > -width / 2 && Math.abs(dy) <= Math.abs(dx);
                if (shaft || head) pixels[y * width + x] = INK;
            }
        }
        return pixels;
    }

    private static int[] padded(int[] src, int width, int height, int pad, int background) {
        int w = width + pad * 2, h = height + pad * 2;
        int[] out = new int[w * h];
        java.util.Arrays.fill(out, background);
        for (int y = 0; y < height; y++)
            System.arraycopy(src, y * width, out, (y + pad) * w + pad, width);
        return out;
    }

    @Test public void signatureIgnoresPadding() {
        int[] tight = ClusterManeuverIcons.signature(arrow(16, 16, false), 16, 16);
        int[] spaced = ClusterManeuverIcons.signature(
                padded(arrow(16, 16, false), 16, 16, 10, CLEAR), 36, 36);
        assertNotNull(tight);
        assertEquals(0, ClusterManeuverIcons.distance(tight, spaced));
    }

    @Test public void signatureIgnoresASolidBackgroundToo() {
        int[] clear = ClusterManeuverIcons.signature(arrow(16, 16, false), 16, 16);
        int[] onWhite = ClusterManeuverIcons.signature(
                padded(arrow(16, 16, false), 16, 16, 6, WHITE), 28, 28);
        assertNotNull(clear);
        assertNotNull(onWhite);
        // Same shape, so the colour difference only smooths the edges.
        assertTrue(ClusterManeuverIcons.distance(clear, onWhite) <= 250);
    }

    @Test public void aLeftArrowNeverMatchesItsMirror() {
        int[] left = ClusterManeuverIcons.signature(arrow(24, 24, false), 24, 24);
        int[] right = ClusterManeuverIcons.signature(arrow(24, 24, true), 24, 24);
        assertNotNull(left);
        assertNotNull(right);
        assertTrue(ClusterManeuverIcons.distance(left, right) > 40);
        Map<String, int[]> templates = new LinkedHashMap<>();
        templates.put("maneuver_turn_normal_right", right);
        assertNull(ClusterManeuverIcons.best(left, templates));
    }

    @Test public void blankOrBadInputHasNoSignature() {
        assertNull(ClusterManeuverIcons.signature(new int[16 * 16], 16, 16));
        assertNull(ClusterManeuverIcons.signature(null, 16, 16));
        assertNull(ClusterManeuverIcons.signature(new int[10], 4, 4));
    }

    @Test public void nothingIsNamedWhenEverythingIsFarAway() {
        int[] icon = ClusterManeuverIcons.signature(arrow(24, 24, false), 24, 24);
        Map<String, int[]> templates = new LinkedHashMap<>();
        templates.put("maneuver_turn_normal_right", ClusterManeuverIcons.signature(arrow(24, 24, true), 24, 24));
        assertNull(ClusterManeuverIcons.best(icon, templates));
        assertNull(ClusterManeuverIcons.best(null, templates));
    }

    /** A filled block in a 24x24 picture; the crop makes its shape the signature. */
    private static int[] block(int width, int height) {
        int[] pixels = new int[24 * 24];
        for (int y = 0; y < height; y++)
            for (int x = 0; x < width; x++) pixels[(4 + y) * 24 + 4 + x] = INK;
        return pixels;
    }

    @Test public void aSharedPictureKeepsTheNameThatComesFirst() {
        int[] slight = ClusterManeuverIcons.signature(block(8, 8), 24, 24);
        assertNotNull(slight);
        Map<String, int[]> templates = new LinkedHashMap<>();
        // The map lists the ramp name first; NAMES order must still win.
        templates.put("maneuver_off_ramp_slight_left", slight);
        templates.put("maneuver_turn_slight_left", slight);
        assertEquals("maneuver_turn_slight_left", ClusterManeuverIcons.best(slight, templates));
    }

    @Test public void twoDifferentMeaningsCloseTogetherAreNotNamed() {
        int[] turn = ClusterManeuverIcons.signature(block(8, 8), 24, 24);
        int[] keep = ClusterManeuverIcons.signature(block(8, 6), 24, 24);
        int[] icon = ClusterManeuverIcons.signature(block(8, 7), 24, 24);
        assertNotNull(turn);
        assertNotNull(keep);
        assertNotNull(icon);
        assertTrue(ClusterManeuverIcons.distance(turn, keep) > 60);
        // Both reads are close and about equally far: a genuinely different picture at the winner's side.
        assertTrue(ClusterManeuverIcons.distance(icon, turn) <= 200);
        assertTrue(ClusterManeuverIcons.distance(icon, keep) <= 200);
        assertTrue(Math.abs(ClusterManeuverIcons.distance(icon, turn)
                - ClusterManeuverIcons.distance(icon, keep)) <= 40);
        Map<String, int[]> templates = new LinkedHashMap<>();
        templates.put("maneuver_turn_normal_left", turn);
        templates.put("maneuver_keep_left", keep);
        assertNull(ClusterManeuverIcons.best(icon, templates));
        // The same picture under two names of one meaning stays named.
        templates.put("maneuver_keep_left", turn);
        assertEquals("maneuver_turn_normal_left", ClusterManeuverIcons.best(turn, templates));
    }

    @Test public void aLeftPictureNeverGetsARightName() {
        int[] left = ClusterManeuverIcons.signature(arrow(24, 24, false), 24, 24);
        int[] right = ClusterManeuverIcons.signature(arrow(24, 24, true), 24, 24);
        Map<String, int[]> templates = new LinkedHashMap<>();
        templates.put("maneuver_turn_normal_left", left);
        templates.put("maneuver_turn_normal_right", right);
        // Two opposite pictures at similar distances are made differently, not misread.
        assertFalse("maneuver_turn_normal_right".equals(ClusterManeuverIcons.best(left, templates)));
    }

    @Test public void everyKnownNameMapsToAnIcon() {
        for (String name : ClusterManeuverIcons.NAMES)
            assertTrue(name, ClusterManeuverIcons.canIconFor(name) >= 0);
        assertEquals(48, ClusterManeuverIcons.canIconFor("maneuver_destination_straight"));
        assertEquals(13, ClusterManeuverIcons.canIconFor("maneuver_off_ramp_slight_right"));
        assertEquals(14, ClusterManeuverIcons.canIconFor("maneuver_off_ramp_normal_left"));
        // An on-ramp keeps the named maneuver's own icon.
        assertEquals(6, ClusterManeuverIcons.canIconFor("maneuver_on_ramp_keep_right"));
        assertEquals(4, ClusterManeuverIcons.canIconFor("maneuver_on_ramp_keep_left"));
        assertEquals(5, ClusterManeuverIcons.canIconFor("maneuver_on_ramp_slight_right"));
        assertEquals(3, ClusterManeuverIcons.canIconFor("maneuver_on_ramp_slight_left"));
        assertEquals(2, ClusterManeuverIcons.canIconFor("maneuver_on_ramp_normal_right"));
        assertEquals(1, ClusterManeuverIcons.canIconFor("maneuver_on_ramp_normal_left"));
        assertEquals(8, ClusterManeuverIcons.canIconFor("maneuver_on_ramp_sharp_right"));
        assertEquals(7, ClusterManeuverIcons.canIconFor("maneuver_on_ramp_sharp_left"));
        assertEquals(10, ClusterManeuverIcons.canIconFor("maneuver_on_ramp_u_turn_right"));
        assertEquals(9, ClusterManeuverIcons.canIconFor("maneuver_on_ramp_u_turn_left"));
        assertEquals(1, ClusterManeuverIcons.canIconFor("maneuver_turn_normal_left"));
        assertEquals(11, ClusterManeuverIcons.canIconFor("maneuver_merge"));
        assertEquals(-1, ClusterManeuverIcons.canIconFor("maneuver_turn"));
        assertEquals(-1, ClusterManeuverIcons.canIconFor("maneuver_camera"));
    }

    /** A hand-built signature: 100 inked cells at the start, everything else empty. */
    private static int[] filled() {
        int[] pixels = new int[24 * 24];
        for (int i = 0; i < 100; i++) pixels[i] = 200;
        return pixels;
    }

    @Test public void twoPicturesWithTheSameMeaningKeepTheTurn() {
        int[] icon = filled();
        int[] a = filled();
        int[] b = filled();
        for (int i = 0; i < 10; i++) {
            a[i] = 0;
            a[100 + i] = 200;
            b[10 + i] = 0;
            b[110 + i] = 200;
        }
        assertEquals(100, ClusterManeuverIcons.distance(icon, a));
        assertEquals(100, ClusterManeuverIcons.distance(icon, b));
        assertEquals(200, ClusterManeuverIcons.distance(a, b));
        Map<String, int[]> templates = new LinkedHashMap<>();
        templates.put("maneuver_turn_slight_left", a);
        templates.put("maneuver_on_ramp_slight_left", b);
        assertEquals("maneuver_turn_slight_left", ClusterManeuverIcons.best(icon, templates));
    }

    @Test public void twoPicturesWithDifferentMeaningsGiveNothing() {
        int[] icon = filled();
        int[] a = filled();
        int[] b = filled();
        for (int i = 0; i < 10; i++) {
            a[i] = 0;
            a[100 + i] = 200;
            b[10 + i] = 0;
            b[110 + i] = 200;
        }
        Map<String, int[]> templates = new LinkedHashMap<>();
        templates.put("maneuver_turn_slight_left", a);
        templates.put("maneuver_turn_slight_right", b);
        assertNull(ClusterManeuverIcons.best(icon, templates));
    }

    @Test public void roundaboutNamesCarryTheHudPicture() {
        assertEquals(21, ClusterManeuverIcons.hudIconFor(
                "maneuver_roundabout_enter_and_exit_cw_normal_right"));
        assertEquals(19, ClusterManeuverIcons.hudIconFor(
                "maneuver_roundabout_enter_and_exit_ccw_u_turn"));
        assertEquals(0, ClusterManeuverIcons.hudIconFor("maneuver_roundabout_enter_cw"));
        assertEquals(0, ClusterManeuverIcons.hudIconFor("maneuver_turn_normal_right"));
    }
}
