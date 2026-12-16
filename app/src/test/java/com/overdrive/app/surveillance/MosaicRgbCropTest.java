package com.overdrive.app.surveillance;

import static org.junit.Assert.*;

import java.util.Arrays;
import java.util.Random;
import org.junit.Test;

public class MosaicRgbCropTest {
    private static final int WIDTH = 320;
    private static final int HEIGHT = 240;
    private static final int TILE_BYTES = WIDTH * HEIGHT * 3;
    private static final long MAX_SEED_AGE_NANOS = 250_000_000L;

    @Test
    public void allQuadrantsMatchPixelReference() {
        byte[] mosaic = new byte[TILE_BYTES * 4];
        new Random(42).nextBytes(mosaic);
        byte[] scratch = new byte[TILE_BYTES];
        for (int q = 0; q < 4; q++) {
            byte[] expected = reference(mosaic, q);
            MosaicRgbCrop.copyInto(mosaic, q, WIDTH, HEIGHT, scratch);
            assertArrayEquals(expected, scratch);
            byte[] owned = MosaicRgbCrop.snapshot(mosaic, q, WIDTH, HEIGHT);
            assertArrayEquals(expected, owned);
            assertNotSame(scratch, owned);
        }
    }

    @Test
    public void mosaicDispatchSharesOnlyItsOwnedSnapshot() {
        byte[] mosaic = new byte[TILE_BYTES * 4];
        new Random(7).nextBytes(mosaic);
        byte[] expected = reference(mosaic, 1);
        byte[] first = MosaicRgbCrop.snapshot(mosaic, 1, WIDTH, HEIGHT);
        byte[] tracker = MosaicRgbCrop.trackerSnapshot(
                mosaic, 1, WIDTH, HEIGHT, first, false, false, -1L, MAX_SEED_AGE_NANOS);
        assertSame(first, tracker);

        // A later readback and dispatch must not overwrite a queued task.
        Arrays.fill(mosaic, (byte) 19);
        byte[] next = MosaicRgbCrop.snapshot(mosaic, 1, WIDTH, HEIGHT);
        assertNotSame(first, next);
        assertArrayEquals(expected, tracker);
        assertArrayEquals(reference(mosaic, 1), next);
    }

    @Test
    public void foveatedDispatchAtSeedAgeLimitCapturesSeparateMosaicPixels() {
        byte[] mosaic = new byte[TILE_BYTES * 4];
        new Random(91).nextBytes(mosaic);
        byte[] expected = reference(mosaic, 3);
        byte[] foveated = new byte[640 * 640 * 3];
        Arrays.fill(foveated, (byte) 11);
        byte[] tracker = MosaicRgbCrop.trackerSnapshot(
                mosaic, 3, WIDTH, HEIGHT, foveated, true, true,
                MAX_SEED_AGE_NANOS, MAX_SEED_AGE_NANOS);
        assertNotSame(foveated, tracker);
        assertEquals(TILE_BYTES, tracker.length);
        Arrays.fill(mosaic, (byte) 0);
        assertArrayEquals(expected, tracker);
        assertEquals(11, foveated[0]);
    }

    @Test
    public void ineligibleFoveatedDispatchDoesNotReadMosaic() {
        byte[] unreadableMosaic = new byte[0];
        byte[] detectorCrop = new byte[WIDTH * HEIGHT * 3];
        assertNull(MosaicRgbCrop.trackerSnapshot(
                unreadableMosaic, 0, WIDTH, HEIGHT, detectorCrop, true, false, 0L, MAX_SEED_AGE_NANOS));
        assertNull(MosaicRgbCrop.trackerSnapshot(
                unreadableMosaic, 0, WIDTH, HEIGHT, detectorCrop, true, true, -1L, MAX_SEED_AGE_NANOS));
        assertNull(MosaicRgbCrop.trackerSnapshot(
                unreadableMosaic, 0, WIDTH, HEIGHT, detectorCrop, true, true,
                MAX_SEED_AGE_NANOS + 1L, MAX_SEED_AGE_NANOS));
    }

    private static byte[] reference(byte[] mosaic, int q) {
        byte[] result = new byte[TILE_BYTES];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                int src = (((q / 2) * HEIGHT + y) * WIDTH * 2
                        + (q % 2) * WIDTH + x) * 3;
                int dst = (y * WIDTH + x) * 3;
                for (int c = 0; c < 3; c++) result[dst + c] = mosaic[src + c];
            }
        }
        return result;
    }
}
