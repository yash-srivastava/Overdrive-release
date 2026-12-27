package com.overdrive.app.rails.panes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** panecopy: which head units draw a pane's display into its layer from this process (#2781). */
public class PaneDrawingTest {
    private static final String LINE = "[%s] XDJA reset setAsyncMode: async = %d";

    @Test
    public void theFirmwareThatMakesTheScreenWaitForItselfIsKnownByItsLibrary() throws IOException {
        assertTrue(resets(filled(5_000) + LINE + filled(900)));
        // BYD's DiLink 3 library knows the mode too, and leaves it alone
        assertFalse(resets(filled(3_000) + "setAsyncMode: transaction failed.\0xdja.sf.disp.init\0" + filled(3_000)));
        assertFalse(resets(""));
    }

    @Test
    public void theLineIsFoundWhereverItLies() throws IOException {
        // also across the pieces the file is read in, at its very start and at its very end
        for (int before = PaneDrawing.PIECE - 60; before < PaneDrawing.PIECE + 4; before++) {
            assertTrue("after " + before + " bytes", resets(filled(before) + LINE + filled(10)));
        }
        assertTrue(resets(LINE));
        assertTrue(resets(filled(2 * PaneDrawing.PIECE - LINE.length()) + LINE));
    }

    @Test
    public void onlyAHeadUnitThatNeedsItCopies() {
        assertFalse(PaneDrawing.copies(PaneDrawing.MODE_AUTO, 29, false, false));
        assertTrue("known firmware", PaneDrawing.copies(PaneDrawing.MODE_AUTO, 29, true, false));
        assertTrue("it stopped while a pane drew", PaneDrawing.copies(PaneDrawing.MODE_AUTO, 30, false, true));
        // from Android 12 on no layer's queue is the screen's own
        assertFalse(PaneDrawing.copies(PaneDrawing.MODE_AUTO, 31, true, true));
        // the switch for tests decides over all that
        assertTrue(PaneDrawing.copies(PaneDrawing.MODE_COPY, 33, false, false));
        assertFalse(PaneDrawing.copies(PaneDrawing.MODE_STRAIGHT, 29, true, true));
        assertEquals(PaneDrawing.MODE_AUTO, PaneDrawing.mode(null));
        assertEquals(PaneDrawing.MODE_AUTO, PaneDrawing.mode("whatever"));
        assertEquals(PaneDrawing.MODE_COPY, PaneDrawing.mode(" Copy "));
        assertEquals(PaneDrawing.MODE_STRAIGHT, PaneDrawing.mode("straight"));
    }

    @Test
    public void onlyAndroid12NeedsAFreshLayerOnceTheHomeWasCovered() {
        assertTrue(PaneLayers.stuckOnceCovered(31));
        assertTrue(PaneLayers.stuckOnceCovered(32));
        for (int fine : new int[] {29, 30, 33, 34}) assertFalse("SDK " + fine, PaneLayers.stuckOnceCovered(fine));
    }

    @Test
    public void whatWasLearnedCountsForTheSameFirmwareOnly() {
        String froze = PaneDrawing.line(PaneFreeze.FROZE, "BYD/x:10/y|1331");
        assertEquals(PaneFreeze.FROZE, PaneDrawing.learned(froze, "BYD/x:10/y|1331"));
        assertEquals(PaneFreeze.NOTHING, PaneDrawing.learned(froze, "BYD/x:10/y|1332"));
        assertEquals(PaneFreeze.FINE, PaneDrawing.learned(PaneDrawing.line(PaneFreeze.FINE, "f"), "f"));
        for (String broken : new String[] {null, "", "froze", "froze ", "soup f", " f"}) {
            assertEquals("'" + broken + "'", PaneFreeze.NOTHING, PaneDrawing.learned(broken, "f"));
        }
    }

    private static boolean resets(String library) throws IOException {
        return PaneDrawing.holds(new ByteArrayInputStream(library.getBytes(StandardCharsets.ISO_8859_1)), PaneDrawing.MARK);
    }

    private static String filled(int n) {
        StringBuilder b = new StringBuilder(n);
        // full of near misses: the line's own first letters
        while (b.length() < n) b.append("XDJA reset setAsync\0");
        return b.substring(0, n);
    }
}
