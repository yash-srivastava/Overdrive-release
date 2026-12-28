package com.overdrive.app.surveillance;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * A touch on the head-unit preview, in mirror-surface px, against the projection snapshot the mirror publishes:
 * state, panelW, panelH, scaleMode, inputDisplay, src(x,y,w,h), dst(x,y,w,h)[, app region on the panel (x,y,w,h),
 * content buffer (w,h)]. Expected values are worked out by hand from the geometry, not from the code.
 */
public class ClusterPreviewTouchMapTest {

    private static final float EXACT = 0.0001f;

    /** Sealion 7 full HDMI: hosted content display 5 fills the 1920x720 panel, buffer 1920x720. */
    private static int[] sealion7(int dstX, int dstY, int dstW, int dstH) {
        return new int[] { 1, 1920, 720, 0, 5, 0, 0, 1920, 720, dstX, dstY, dstW, dstH,
                0, 0, 1920, 720, 1920, 720 };
    }

    /** A hosted app in the middle half of the panel drawn from a buffer at twice its size (content scale 50 %). */
    private static final int[] HALF_SCALE_HOSTED = { 1, 1920, 720, 0, 7, 0, 0, 1920, 720, 0, 0, 1920, 720,
            480, 0, 960, 720, 1920, 1440 };

    @Test
    public void sl7FullHdmiExactFitCentre() {
        int[] s = sealion7(0, 0, 1280, 480);
        assertArrayEquals(new float[] { 960f, 360f }, ClusterInputRelay.toInputDisplay(s, 640f, 240f), EXACT);
        assertArrayEquals(new float[] { 0f, 0f }, ClusterInputRelay.toInputDisplay(s, 0f, 0f), EXACT);
        assertArrayEquals(new float[] { 1918.5f, 718.5f },
                ClusterInputRelay.toInputDisplay(s, 1279f, 479f), EXACT);
    }

    @Test
    public void sl7LetterboxedPreviewBandIsInert() {
        // 1920x720 into 1280x600: 1280x480 picture, 60 px bands above and below.
        int[] s = sealion7(0, 60, 1280, 480);
        assertArrayEquals(new float[] { 960f, 360f }, ClusterInputRelay.toInputDisplay(s, 640f, 300f), EXACT);
        assertFalse(ClusterInputRelay.pressLandsOnApp(s, 640f, 30f));
        assertTrue(ClusterInputRelay.pressLandsOnApp(s, 640f, 60f));
        assertTrue(ClusterInputRelay.pressLandsOnApp(s, 640f, 539.9f));
        assertFalse(ClusterInputRelay.pressLandsOnApp(s, 640f, 540f));
    }

    @Test
    public void portraitHeadUnitPreview() {
        // A head unit turned to portrait: 720x1104 view, 720x270 picture with 417 px above it.
        int[] s = sealion7(0, 417, 720, 270);
        assertArrayEquals(new float[] { 960f, 360f }, ClusterInputRelay.toInputDisplay(s, 360f, 552f), EXACT);
        assertArrayEquals(new float[] { 0f, 0f }, ClusterInputRelay.toInputDisplay(s, 0f, 417f), EXACT);
        assertFalse(ClusterInputRelay.pressLandsOnApp(s, 360f, 416f));
    }

    @Test
    public void subPixelPrecisionKept() {
        int[] s = sealion7(0, 0, 1280, 480);
        assertArrayEquals(new float[] { 960.75f, 360.375f },
                ClusterInputRelay.toInputDisplay(s, 640.5f, 240.25f), EXACT);
    }

    @Test
    public void hostedContentScaleMapsIntoTheBuffer() {
        assertArrayEquals(new float[] { 960f, 720f },
                ClusterInputRelay.toInputDisplay(HALF_SCALE_HOSTED, 960f, 360f), EXACT);
        assertArrayEquals(new float[] { 0f, 0f },
                ClusterInputRelay.toInputDisplay(HALF_SCALE_HOSTED, 480f, 0f), EXACT);
        assertArrayEquals(new float[] { 1918f, 1438f },
                ClusterInputRelay.toInputDisplay(HALF_SCALE_HOSTED, 1439f, 719f), EXACT);
    }

    @Test
    public void pressOutsideTheAppRegionIsInert() {
        assertFalse(ClusterInputRelay.pressLandsOnApp(HALF_SCALE_HOSTED, 479.5f, 360f));
        assertFalse(ClusterInputRelay.pressLandsOnApp(HALF_SCALE_HOSTED, 1440f, 360f));
        assertTrue(ClusterInputRelay.pressLandsOnApp(HALF_SCALE_HOSTED, 480f, 360f));
        assertTrue(ClusterInputRelay.pressLandsOnApp(HALF_SCALE_HOSTED, 1439.5f, 719.5f));
    }

    @Test
    public void dragLeavingThePictureClampsToTheAppEdge() {
        assertArrayEquals(new float[] { 0f, 719f },
                ClusterInputRelay.toInputDisplay(sealion7(0, 0, 1280, 480), -50f, 999f), EXACT);
        assertArrayEquals(new float[] { 1919f, 0f },
                ClusterInputRelay.toInputDisplay(HALF_SCALE_HOSTED, 2000f, -10f), EXACT);
    }

    @Test
    public void di3LegacySnapshotMapsToTheFissionPanel() {
        // DiLink 3: no app region, the fission display itself takes the input.
        int[] s = { 1, 1920, 720, 0, 1, 0, 0, 1920, 720, 0, 30, 1280, 480 };
        assertArrayEquals(new float[] { 960f, 360f }, ClusterInputRelay.toInputDisplay(s, 640f, 270f), EXACT);
        assertFalse(ClusterInputRelay.pressLandsOnApp(s, 640f, 10f));
        assertTrue(ClusterInputRelay.pressLandsOnApp(s, 640f, 270f));
    }

    @Test
    public void zoomCropMapsThroughTheSourceCrop() {
        // ZOOM of 1920x720 into 960x720: the middle 960x720 of the panel fills the view.
        int[] s = { 1, 1920, 720, 2, 1, 480, 0, 960, 720, 0, 0, 960, 720 };
        assertArrayEquals(new float[] { 960f, 360f }, ClusterInputRelay.toInputDisplay(s, 480f, 360f), EXACT);
        assertArrayEquals(new float[] { 480f, 0f }, ClusterInputRelay.toInputDisplay(s, 0f, 0f), EXACT);
    }

    @Test
    public void pressNeedsALiveMappingOffTheHeadUnit() {
        int[] stopped = sealion7(0, 0, 1280, 480);
        stopped[0] = 0;
        assertFalse(ClusterInputRelay.pressLandsOnApp(stopped, 640f, 240f));
        int[] headUnit = sealion7(0, 0, 1280, 480);
        headUnit[4] = 0;
        assertFalse(ClusterInputRelay.pressLandsOnApp(headUnit, 640f, 240f));
        assertFalse(ClusterInputRelay.pressLandsOnApp(null, 640f, 240f));
        assertFalse(ClusterInputRelay.pressLandsOnApp(new int[] { 1, 1920, 720 }, 640f, 240f));
    }
}
