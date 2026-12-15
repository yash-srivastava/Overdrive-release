package com.overdrive.app.surveillance;

/** Packed RGB888 quadrants from a 2x2 mosaic, in TL/TR/BL/BR order. */
final class MosaicRgbCrop {
    private MosaicRgbCrop() {}

    /** Copy rows directly into caller-owned storage. */
    static void copyInto(byte[] mosaic, int quadrant, int width, int height, byte[] dest) {
        int rowBytes = width * 3;
        int stride = rowBytes * 2;
        int srcOffset = (quadrant / 2) * height * stride + (quadrant % 2) * rowBytes;
        for (int y = 0; y < height; y++) {
            System.arraycopy(mosaic, srcOffset, dest, y * rowBytes, rowBytes);
            srcOffset += stride;
        }
    }

    /** Independent snapshot; safe to hand off after the readback buffer is reused. */
    static byte[] snapshot(byte[] mosaic, int quadrant, int width, int height) {
        byte[] result = new byte[width * height * 3];
        copyInto(mosaic, quadrant, width, height, result);
        return result;
    }

    /** Shares the owned mosaic crop or snapshots the mosaic for an eligible foveated seed. */
    static byte[] trackerSnapshot(byte[] mosaic, int quadrant, int width, int height,
                                  byte[] detectorCrop, boolean usedFoveated, boolean hasAffine,
                                  long ageAtDispatchNanos, long maxSeedAgeNanos) {
        if (!usedFoveated) return detectorCrop;
        if (!hasAffine || ageAtDispatchNanos < 0 || ageAtDispatchNanos > maxSeedAgeNanos) return null;
        return snapshot(mosaic, quadrant, width, height);
    }
}
