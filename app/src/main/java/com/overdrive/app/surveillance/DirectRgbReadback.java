package com.overdrive.app.surveillance;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** One GL lane: prepare from mapped memory, publish only after a valid unmap. */
final class DirectRgbReadback {
    enum Mode { JAVA, NATIVE, VERIFY }

    // NATIVE compares its first frames with Java; a mismatch falls back for this lane.
    static final int NATIVE_SELF_CHECK_FRAMES = 30;

    interface NativePacker {
        boolean pack(ByteBuffer rgba, byte[] rgb);
    }

    private final RgbaReadback packer;
    private final NativePacker nativePacker;
    private final Mode mode;
    private byte[] published;
    private byte[] staging;
    // One row of scratch is enough for direct Java packing into caller-owned output.
    private final byte[] fallbackRow;
    private boolean packedFallback;
    private boolean copied;
    private boolean packed;
    private boolean nativeDisabled;
    private int selfCheckFrames;
    private boolean lastNative;
    private boolean lastCompared;
    private boolean lastMismatch;

    DirectRgbReadback(int width, int height, Mode mode) {
        this(width, height, mode, null);
    }

    // Injectable native call lets JVM tests exercise the publication contract.
    DirectRgbReadback(int width, int height, Mode mode, NativePacker nativePacker) {
        packer = new RgbaReadback(width, height);
        this.nativePacker = nativePacker == null ? packer::tryNativePack : nativePacker;
        this.mode = mode == null ? Mode.JAVA : mode;
        selfCheckFrames = this.mode == Mode.NATIVE ? NATIVE_SELF_CHECK_FRAMES : 0;
        published = new byte[width * height * 3];
        packer.reserveScratch();
        if (this.mode != Mode.JAVA) staging = new byte[published.length];
        fallbackRow = new byte[width * 4];
    }

    void prepare(ByteBuffer rgba) {
        copied = false;
        packed = false;
        packedFallback = false;
        if ((mode == Mode.VERIFY || selfCheckFrames > 0) && !nativeDisabled) {
            copied = packer.copyRgba(rgba);
            if (!copied) return;
        }
        if (mode != Mode.JAVA && !nativeDisabled) {
            packed = nativePacker.pack(rgba, staging);
        }
        if (!packed && !copied) {
            if (mode == Mode.NATIVE && !nativeDisabled && selfCheckFrames == 0) {
                // The full scratch was released after warmup. Stage the rare
                // fallback so a failed unmap cannot publish it.
                packedFallback = packer.packRows(rgba, staging, fallbackRow);
            } else {
                copied = packer.copyRgba(rgba);
            }
        }
    }

    /**
     * Pack into a caller-owned, unpublished RGB buffer. The caller can allocate
     * this buffer before taking a camera-texture lock, avoiding the extra full
     * RGB copy that would otherwise be needed to detach the published frame.
     */
    void prepareInto(ByteBuffer rgba, byte[] output) {
        copied = false;
        packed = false;
        packedFallback = false;
        if (output == null || output.length != published.length) return;

        // Java mode can convert directly from the mapped rows into unpublished
        // output. This avoids copying a full RGBA frame into scratch first.
        if (mode == Mode.JAVA || nativeDisabled) {
            packedFallback = packer.packRows(rgba, output, fallbackRow);
            return;
        }

        packed = nativePacker.pack(rgba, output);
        if (packed && (mode == Mode.VERIFY || selfCheckFrames > 0)) {
            // Keep the Java reference only when native packing actually succeeded.
            rgba.position(0);
            copied = packer.copyRgba(rgba);
            if (!copied) {
                packed = false;
                nativeDisabled = true;
                rgba.position(0);
                packedFallback = packer.packRows(rgba, output, fallbackRow);
            }
        }
        if (!packed && !packedFallback) {
            // Native unavailable/failed: pack directly into the unpublished target.
            rgba.position(0);
            packedFallback = packer.packRows(rgba, output, fallbackRow);
        }
    }

    /** Complete a caller-owned pack only after the GL mapping is valid. */
    byte[] finishInto(boolean valid, byte[] output) {
        lastNative = false;
        lastCompared = false;
        lastMismatch = false;
        try {
            if (!valid || output == null || output.length != published.length
                    || (!packed && !copied && !packedFallback)) return null;
            if (packed || packedFallback) {
                lastNative = packed;
                if (packed && copied) {
                    packer.packCopied(staging);
                    lastCompared = true;
                    if (selfCheckFrames > 0) selfCheckFrames--;
                    if (!Arrays.equals(staging, output)) {
                        // Publish the reference, not the bad native result.
                        lastMismatch = true;
                        nativeDisabled = true;
                        System.arraycopy(staging, 0, output, 0, staging.length);
                        staging = null;
                        return output;
                    }
                    // Only release after a successful comparison and valid unmap.
                    if (mode == Mode.NATIVE && selfCheckFrames == 0) packer.clear();
                }
            } else {
                packer.packCopied(output);
            }
            return output;
        } finally {
            packed = false;
            packedFallback = false;
            copied = false;
        }
    }

    byte[] finish(boolean valid) {
        lastNative = false;
        lastCompared = false;
        lastMismatch = false;
        try {
            if (!valid || (!packed && !copied && !packedFallback)) return null;
            if (packed || packedFallback) {
                lastNative = packed;
                if (packed && copied) {
                    packer.packCopied(published);
                    lastCompared = true;
                    if (selfCheckFrames > 0) selfCheckFrames--;
                    if (!Arrays.equals(published, staging)) {
                        // Publish the reference, not the bad native result.
                        lastMismatch = true;
                        nativeDisabled = true;
                        staging = null;
                        return published;
                    }
                    // Only release after a successful comparison and valid unmap.
                    if (mode == Mode.NATIVE && selfCheckFrames == 0) packer.clear();
                }
                byte[] previous = published;
                published = staging;
                staging = previous;
            } else {
                packer.packCopied(published);
            }
            return published;
        } finally {
            packed = false;
            packedFallback = false;
            copied = false;
        }
    }

    boolean lastNative() { return lastNative; }
    boolean lastCompared() { return lastCompared; }
    boolean lastMismatch() { return lastMismatch; }
}
