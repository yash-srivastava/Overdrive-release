package com.overdrive.app.surveillance;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PlainMosaicShaderTest {
    @Test
    public void onlyPlainFourCameraGridCanUseFastPath() {
        assertTrue(PlainMosaicShader.eligible(0, 0, 0f, 0f, false, false));
        for (int layout : new int[] {1, 2, 3, -1}) {
            assertFalse(PlainMosaicShader.eligible(layout, 0, 0f, 0f, false, false));
        }
        assertFalse(PlainMosaicShader.eligible(0, 1, 0f, 0f, false, false));
        assertFalse(PlainMosaicShader.eligible(0, 0, 0.01f, 0f, false, false));
        assertFalse(PlainMosaicShader.eligible(0, 0, 0f, 0.01f, false, false));
        assertFalse(PlainMosaicShader.eligible(0, 0, 0f, 0f, true, false));
        assertFalse(PlainMosaicShader.eligible(0, 0, 0f, 0f, false, true));
    }

    @Test
    public void bothTextureTargetsUseTheSharedGridMappingAndSingleSample() {
        float[] offsets = {0.25f, 0.75f, 0.5f, 0f};
        for (boolean texture2D : new boolean[] {false, true}) {
            String shader = PlainMosaicShader.fragment(offsets, texture2D);
            assertTrue(shader.contains(texture2D ? "uniform sampler2D uCameraTex;"
                : "uniform samplerExternalOES uCameraTex;"));
            assertTrue(shader.contains("float frontOffset = 0.25000;"));
            assertTrue(shader.contains("float rightOffset = 0.75000;"));
            assertTrue(shader.contains("float rearOffset  = 0.50000;"));
            assertTrue(shader.contains("float leftOffset  = 0.00000;"));
            assertTrue(shader.contains(PlainMosaicShader.GRID_COORDS));
            assertTrue(shader.contains("texture2D(uCameraTex, " + PlainMosaicShader.GRID_SAMPLE));
            assertFalse(shader.contains("uWindshieldTex"));
            assertFalse(shader.contains("uOverlayTex"));
            assertFalse(shader.contains("uRectify"));
        }
    }
}
