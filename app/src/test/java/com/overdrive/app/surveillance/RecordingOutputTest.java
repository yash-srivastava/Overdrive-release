package com.overdrive.app.surveillance;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class RecordingOutputTest {
    @Test public void nativeWhenUnsetOrLarger() {
        assertArrayEquals(new int[] {2560, 1920}, RecordingOutput.encoderSize(2560, 1920, 0));
        assertArrayEquals(new int[] {2560, 1920}, RecordingOutput.encoderSize(2560, 1920, 4000));
    }

    @Test public void everyOfferedSizeSuitsTheCpuResampler() {
        // CpuMosaicCompositor remapGrid needs width and height in multiples of 4.
        int[][] profiles = {{2560, 1920}, {2560, 1440}};
        for (int[] p : profiles) {
            for (int w : RecordingOutput.WIDTHS) {
                int[] s = RecordingOutput.encoderSize(p[0], p[1], w);
                assertEquals(0, s[0] % 4);
                assertEquals(0, s[1] % 4);
            }
        }
    }

    @Test public void heightFollowsTheProfileAspectInMultiplesOf16() {
        assertArrayEquals(new int[] {1280, 960}, RecordingOutput.encoderSize(2560, 1920, 1280));
        assertArrayEquals(new int[] {1920, 1440}, RecordingOutput.encoderSize(2560, 1920, 1920));
        assertArrayEquals(new int[] {1600, 1200}, RecordingOutput.encoderSize(2560, 1920, 1600));
        assertArrayEquals(new int[] {1280, 720}, RecordingOutput.encoderSize(2560, 1440, 1280));
    }

    private static final long SEAL = 2560L * 1920L;

    @Test public void noScalingWithoutANativeSizeOrAtNative() {
        // Native selected: the pipeline passes 0, so every profile keeps its bitrate (Tang, 720p, OEM).
        assertEquals(6_000_000, RecordingOutput.scaleBitrate(6_000_000, 2560, 1440, 0));
        assertEquals(6_000_000, RecordingOutput.scaleBitrate(6_000_000, 1280, 720, 0));
        assertEquals(6_000_000, RecordingOutput.scaleBitrate(6_000_000, 2560, 1920, SEAL));
    }

    @Test public void bitrateScalesWithPixelsToThePowerOfThreeQuarters() {
        // (0.5625)^0.75 = 0.6495 and (0.25)^0.75 = 0.3536
        assertBetween(3_895_000, 3_900_000, RecordingOutput.scaleBitrate(6_000_000, 1920, 1440, SEAL));
        assertBetween(2_120_000, 2_125_000, RecordingOutput.scaleBitrate(6_000_000, 1280, 960, SEAL));
    }

    @Test public void bitrateKeepsAFloor() {
        assertEquals(1_000_000, RecordingOutput.scaleBitrate(2_000_000, 960, 720, SEAL));
        assertEquals(800_000, RecordingOutput.scaleBitrate(800_000, 960, 720, SEAL));
    }

    private static void assertBetween(int lo, int hi, int actual) {
        org.junit.Assert.assertTrue(actual + " not in [" + lo + ", " + hi + "]", actual >= lo && actual <= hi);
    }
}
