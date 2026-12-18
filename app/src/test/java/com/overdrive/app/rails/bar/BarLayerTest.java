package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.rails.bar.BarContract;

import org.junit.Test;

/**
 * fewer-layers: a band surface's layer as core keeps it: opaque only on the launcher's ask for a frame already queued,
 * at core's latest epoch, never while a resize is under way; translucent at once on its ask or before a resize.
 */
public class BarLayerTest {
    private static final int T = BarContract.LAYER_TRANSLUCENT;
    private static final int O = BarContract.LAYER_OPAQUE;

    private static BarLayer layer() {
        return new BarLayer(1920, 104);
    }

    @Test
    public void bornTranslucentAtEpochZero() {
        BarLayer l = layer();
        assertEquals(T, l.mode());
        assertEquals(0, l.epoch());
        assertFalse(l.blocked());
    }

    @Test
    public void opaqueOnAskForAQueuedFrame_once() {
        BarLayer l = layer();
        assertEquals(O, l.ask(0, O, 12L));
        assertEquals(O, l.mode());
        assertEquals("already opaque", BarLayer.KEEP, l.ask(0, O, 13L));
        assertEquals(O, l.mode());
    }

    @Test
    public void opaqueRefused_withoutAFrame_atAnotherEpoch_orForAnUnknownMode() {
        BarLayer l = layer();
        assertEquals(BarLayer.KEEP, l.ask(0, O, 0L));
        assertEquals(BarLayer.KEEP, l.ask(0, O, -1L));
        assertEquals(BarLayer.KEEP, l.ask(1, O, 5L));
        assertEquals(BarLayer.KEEP, l.ask(0, 7, 5L));
        assertEquals(T, l.mode());
    }

    @Test
    public void eachAsk_saysWhatItDid_forTheDebugLog() {
        BarLayer l = layer();
        l.ask(0, O, 0L);
        assertEquals(BarLayer.ASK_NO_FRAME, l.why());
        l.ask(1, O, 5L);
        assertEquals(BarLayer.ASK_OLD_EPOCH, l.why());
        l.ask(0, 7, 5L);
        assertEquals(BarLayer.ASK_UNKNOWN, l.why());
        l.ask(0, T, 0L);
        assertEquals(BarLayer.ASK_ALREADY, l.why());
        assertEquals(O, l.ask(0, O, 5L));
        assertEquals(BarLayer.ASK_DONE, l.why());
        l.ask(0, O, 6L);
        assertEquals(BarLayer.ASK_ALREADY, l.why());
        l.showing(1920, 160);
        l.ask(0, O, 7L);
        assertEquals("a resize first, whatever the epoch", BarLayer.ASK_RESIZING, l.why());
        assertEquals("1920x104", l.size());
        assertEquals("refused: a resize is under way", BarLayer.describe(BarLayer.ASK_RESIZING));
        l.ask(0, T, 0L);
        assertEquals(BarLayer.ASK_ALREADY, l.why());
    }

    @Test
    public void translucentOnAsk_atAnyEpoch() {
        BarLayer l = layer();
        assertEquals("already translucent", BarLayer.KEEP, l.ask(0, T, 0L));
        l.ask(0, O, 3L);
        assertEquals(T, l.ask(5, T, 0L));
        assertEquals(T, l.mode());
    }

    @Test
    public void failedPutsTheModeBack() {
        BarLayer l = layer();
        assertEquals(O, l.ask(0, O, 3L));
        l.failed(T);
        assertEquals(T, l.mode());
    }

    @Test
    public void resize_clearsAnOpaqueLayerAndHoldsItTranslucentUntilItLands() {
        BarLayer l = layer();
        l.ask(0, O, 3L);
        assertEquals(BarLayer.CLEAR, l.showing(1920, 160));
        assertEquals(T, l.mode());
        assertTrue(l.blocked());
        assertEquals("not while the resize is under way", BarLayer.KEEP, l.ask(0, O, 9L));
        assertEquals("translucent asks still answer", BarLayer.KEEP, l.ask(0, T, 0L));
        // The surface has its new size, and the launcher was told: the next epoch, told unasked.
        assertEquals(BarLayer.NOTIFY, l.resized(1920, 160));
        assertFalse(l.blocked());
        assertEquals(1, l.epoch());
        assertEquals("an ask made before it landed", BarLayer.KEEP, l.ask(0, O, 10L));
        assertEquals(O, l.ask(1, O, 11L));
    }

    @Test
    public void resizeOfATranslucentLayer_stillMovesTheEpoch() {
        BarLayer l = layer();
        assertEquals("nothing to clear", 0, l.showing(1920, 160));
        assertTrue(l.blocked());
        assertEquals(BarLayer.NOTIFY, l.resized(1920, 160));
        assertEquals(1, l.epoch());
        assertEquals(BarLayer.KEEP, l.ask(0, O, 4L));
    }

    @Test
    public void sameSize_isNoResize() {
        BarLayer l = layer();
        l.ask(0, O, 3L);
        assertEquals(0, l.showing(1920, 104));
        assertEquals(O, l.mode());
        assertEquals("SurfaceView's surfaceChanged after surfaceCreated", 0, l.resized(1920, 104));
        assertEquals(0, l.epoch());
        assertEquals(O, l.mode());
    }

    @Test
    public void resizeTakenBack_beforeItLanded_endsTheBlockAtOnce() {
        BarLayer l = layer();
        l.ask(0, O, 3L);
        assertEquals(BarLayer.CLEAR, l.showing(1920, 160));
        assertEquals(BarLayer.NOTIFY, l.showing(1920, 104));
        assertFalse(l.blocked());
        assertEquals(1, l.epoch());
        assertEquals(T, l.mode());
        assertEquals(O, l.ask(1, O, 8L));
    }

    @Test
    public void twoResizesInARow_blockUntilTheLastLands() {
        BarLayer l = layer();
        assertEquals(0, l.showing(1920, 160));
        assertEquals(0, l.showing(1920, 6));
        assertTrue(l.blocked());
        assertEquals(BarLayer.NOTIFY, l.resized(1920, 6));
        assertEquals(1, l.epoch());
        assertEquals(0, l.showing(1920, 6));
    }

    @Test
    public void aNewRenderer_findsTheLayerTranslucentAtEpochZero() {
        BarLayer l = layer();
        l.showing(1920, 160);
        l.resized(1920, 160);
        assertEquals(O, l.ask(1, O, 5L));
        assertTrue("an opaque layer clears", l.renderer());
        assertEquals(T, l.mode());
        assertEquals(0, l.epoch());
        assertFalse("a translucent one has nothing to clear", l.renderer());
        assertEquals("the new renderer's first ask", O, l.ask(0, O, 6L));
    }

    @Test
    public void aNewRenderer_duringAResize_keepsItBlocked() {
        BarLayer l = layer();
        l.showing(1920, 160);
        l.renderer();
        assertTrue(l.blocked());
        assertEquals(BarLayer.KEEP, l.ask(0, O, 5L));
        assertEquals(BarLayer.NOTIFY, l.resized(1920, 160));
        assertEquals(1, l.epoch());
    }

    @Test
    public void aSizeChangeCoreDidNotStart_clearsAndMovesTheEpoch() {
        BarLayer l = layer();
        l.ask(0, O, 3L);
        assertEquals(BarLayer.CLEAR | BarLayer.NOTIFY, l.resized(1080, 104));
        assertEquals(T, l.mode());
        assertEquals(1, l.epoch());
        assertFalse(l.blocked());
    }
}
