package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;

import com.overdrive.app.server.SurveillanceConfigSliders.Distance;

import org.junit.Test;

public class SurveillanceConfigSlidersTest {
    @Test
    public void sensitivityPreservesLegacyReadback() {
        int[] blocks = {4, 3, 2, 2, 1};
        int[] readback = {1, 2, 3, 3, 5};
        for (int i = 0; i < blocks.length; i++) {
            assertEquals(blocks[i], SurveillanceConfigSliders.requiredBlocks(i + 1));
            assertEquals(readback[i], SurveillanceConfigSliders.sensitivityLevel(blocks[i]));
        }
        assertEquals(1, SurveillanceConfigSliders.sensitivityLevel(10));
        assertEquals(5, SurveillanceConfigSliders.sensitivityLevel(0));
        assertEquals(2, SurveillanceConfigSliders.requiredBlocks(0));
        assertEquals(2, SurveillanceConfigSliders.requiredBlocks(6));
    }

    @Test
    public void distanceSlidersPreserveSizesLabelsAndDefaults() {
        float[] sizes = {0.25f, 0.18f, 0.12f, 0.08f, 0.05f};
        String[] labels = {"CLOSE (~3m)", "NEAR (~5m)", "MEDIUM (~8m)",
                "FAR (~10m)", "VERY_FAR (~15m)"};
        for (int i = 0; i < sizes.length; i++) {
            Distance preset = Distance.forSlider(i + 1);
            assertEquals(sizes[i], preset.minObjectSize, 0f);
            assertEquals(labels[i], preset.label);
            assertEquals(i + 1, SurveillanceConfigSliders.distanceLevel(sizes[i]));
            assertEquals(preset, Distance.forName(preset.name()));
        }
        assertEquals(Distance.MEDIUM, Distance.forSlider(-1));
        assertEquals(Distance.MEDIUM, Distance.forSlider(6));
        assertEquals(Distance.MEDIUM, Distance.forName("CUSTOM"));
        assertEquals(Distance.MEDIUM, Distance.forName("unknown"));
        assertEquals(Distance.CLOSE, Distance.forName("close"));
        assertEquals(Distance.MEDIUM, Distance.forName(" CLOSE "));
    }

    @Test
    public void httpMetresPreserveCutoffs() {
        assertEquals(Distance.MEDIUM, Distance.forMetres(6));
        assertEquals(Distance.MEDIUM, Distance.forMetres(8));
        assertEquals(Distance.FAR, Distance.forMetres(9));
        assertEquals(Distance.FAR, Distance.forMetres(12));
        assertEquals(Distance.VERY_FAR, Distance.forMetres(13));
        assertEquals(Distance.VERY_FAR, Distance.forMetres(Integer.MAX_VALUE));
    }

    @Test
    public void distanceReadbackPreservesInclusiveBoundaries() {
        float[] thresholds = {0.22f, 0.15f, 0.10f, 0.06f};
        for (int i = 0; i < thresholds.length; i++) {
            assertEquals(i + 1, SurveillanceConfigSliders.distanceLevel(thresholds[i]));
            assertEquals(i + 2, SurveillanceConfigSliders.distanceLevel(Math.nextDown(thresholds[i])));
        }
        assertEquals(1, SurveillanceConfigSliders.distanceLevel(Float.POSITIVE_INFINITY));
        assertEquals(5, SurveillanceConfigSliders.distanceLevel(Float.NaN));
        assertEquals(5, SurveillanceConfigSliders.distanceLevel(Float.NEGATIVE_INFINITY));
    }
}
