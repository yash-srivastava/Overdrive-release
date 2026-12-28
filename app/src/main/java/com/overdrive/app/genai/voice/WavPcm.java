package com.overdrive.app.genai.voice;

import java.nio.charset.StandardCharsets;

/**
 * Minimal RIFF/WAVE reader and PCM helpers for a spoken reply. Pure Java so the JVM tests can
 * build synthetic waves; malformed input is rejected with {@link IllegalArgumentException}.
 */
final class WavPcm {

    /** Decoded 16-bit PCM; {@code sampleRate} is the header's rate before any resampling. */
    static final class Decoded {
        final short[] pcm;
        final int sampleRate;

        Decoded(short[] pcm, int sampleRate) {
            this.pcm = pcm;
            this.sampleRate = sampleRate;
        }
    }

    private static final int FORMAT_PCM = 1;
    private static final int FORMAT_EXTENSIBLE = 0xFFFE;

    /** Speech comes at 8 to 48 kHz; a resampler for an absurd header rate would need far too much memory. */
    private static final int MIN_RATE = 8_000;
    private static final int MAX_RATE = 48_000;

    private WavPcm() {
    }

    /** Parses a RIFF/WAVE file. */
    static Decoded parse(byte[] wav) {
        if (wav == null || wav.length < 12) {
            throw new IllegalArgumentException("Not a WAV file.");
        }
        if (!"RIFF".equals(ascii(wav, 0)) || !"WAVE".equals(ascii(wav, 8))) {
            throw new IllegalArgumentException("Not a WAV file.");
        }
        int channels = 0;
        int sampleRate = 0;
        boolean haveFormat = false;
        int offset = 12;
        while ((long) offset + 8 <= wav.length) {
            String id = ascii(wav, offset);
            long size = readUInt32(wav, offset + 4);
            int dataStart = offset + 8;
            if ("fmt ".equals(id)) {
                if (size < 16 || (long) dataStart + 16 > wav.length) {
                    throw new IllegalArgumentException("Truncated fmt chunk.");
                }
                int format = readUInt16(wav, dataStart);
                channels = readUInt16(wav, dataStart + 2);
                sampleRate = (int) readUInt32(wav, dataStart + 4);
                int bits = readUInt16(wav, dataStart + 14);
                if (format == FORMAT_EXTENSIBLE) {
                    // The real format is in the sub-format GUID; only its first two bytes are
                    // needed. Anything but PCM (float in particular) would play as noise.
                    if (size < 40 || (long) dataStart + 40 > wav.length) {
                        throw new IllegalArgumentException("Truncated extensible fmt chunk.");
                    }
                    if (readUInt16(wav, dataStart + 24) != FORMAT_PCM) {
                        throw new IllegalArgumentException("Unsupported WAV sub-format.");
                    }
                } else if (format != FORMAT_PCM) {
                    throw new IllegalArgumentException("Unsupported WAV format " + format + ".");
                }
                if (bits != 16) {
                    throw new IllegalArgumentException("Only 16-bit WAV is supported.");
                }
                if (channels != 1 && channels != 2) {
                    throw new IllegalArgumentException("Only mono or stereo WAV is supported.");
                }
                if (sampleRate < MIN_RATE || sampleRate > MAX_RATE) {
                    throw new IllegalArgumentException("Unsupported WAV sample rate.");
                }
                haveFormat = true;
            } else if ("data".equals(id)) {
                if (!haveFormat) {
                    throw new IllegalArgumentException("data chunk before fmt chunk.");
                }
                // Some servers stream wav with a zero or 0xFFFFFFFF size: take the rest.
                long available = wav.length - dataStart;
                long use = (size == 0 || size > available) ? available : size;
                return decode(wav, dataStart, (int) use, channels, sampleRate);
            }
            // Chunks are word-aligned: an odd size carries one pad byte.
            long next = dataStart + size + (size & 1);
            if (next <= offset || next > wav.length) {
                // A malformed size would loop forever; a truncated trailing chunk is the end.
                break;
            }
            offset = (int) next;
        }
        throw new IllegalArgumentException("WAV file has no data chunk.");
    }

    private static Decoded decode(byte[] wav, int start, int length, int channels, int sampleRate) {
        int frames = length / (2 * channels);
        int sampleCount = frames * channels;
        short[] interleaved = new short[sampleCount];
        for (int i = 0; i < sampleCount; i++) {
            interleaved[i] = (short) ((wav[start + i * 2] & 0xFF)
                    | (wav[start + i * 2 + 1] << 8));
        }
        if (channels == 1) return new Decoded(interleaved, sampleRate);
        short[] mono = new short[frames];
        for (int f = 0; f < frames; f++) {
            int left = interleaved[f * 2];
            int right = interleaved[f * 2 + 1];
            mono[f] = (short) ((left + right) / 2);
        }
        return new Decoded(mono, sampleRate);
    }

    /** RMS of a PCM16 range, as a fraction of full scale. Out-of-range input is clamped. */
    static double rms(short[] pcm, int offset, int length) {
        if (pcm == null || length <= 0 || offset < 0 || offset >= pcm.length) return 0;
        int count = Math.min(length, pcm.length - offset);
        double sum = 0;
        for (int i = 0; i < count; i++) {
            double normalized = pcm[offset + i] / 32768.0;
            sum += normalized * normalized;
        }
        return Math.sqrt(sum / count);
    }

    /** PCM16 to little-endian bytes. */
    static byte[] toLittleEndian(short[] pcm) {
        if (pcm == null) return new byte[0];
        byte[] out = new byte[pcm.length * 2];
        for (int i = 0; i < pcm.length; i++) {
            out[i * 2] = (byte) (pcm[i] & 0xFF);
            out[i * 2 + 1] = (byte) ((pcm[i] >> 8) & 0xFF);
        }
        return out;
    }

    /** Mono 16-bit PCM in a canonical 44-byte-header RIFF/WAVE file; null is a header only. */
    static byte[] encode(short[] pcm, int sampleRate) {
        byte[] data = toLittleEndian(pcm);
        int rate = sampleRate > 0 ? sampleRate : 16_000;
        byte[] out = new byte[44 + data.length];
        putAscii(out, 0, "RIFF");
        putUInt32(out, 4, 36L + data.length);
        putAscii(out, 8, "WAVE");
        putAscii(out, 12, "fmt ");
        putUInt32(out, 16, 16L);
        putUInt16(out, 20, FORMAT_PCM);
        putUInt16(out, 22, 1);
        putUInt32(out, 24, rate);
        putUInt32(out, 28, (long) rate * 2);
        putUInt16(out, 32, 2);
        putUInt16(out, 34, 16);
        putAscii(out, 36, "data");
        putUInt32(out, 40, data.length);
        System.arraycopy(data, 0, out, 44, data.length);
        return out;
    }

    private static void putAscii(byte[] out, int offset, String text) {
        for (int i = 0; i < text.length(); i++) {
            out[offset + i] = (byte) text.charAt(i);
        }
    }

    private static void putUInt16(byte[] out, int offset, int value) {
        out[offset] = (byte) (value & 0xFF);
        out[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    }

    private static void putUInt32(byte[] out, int offset, long value) {
        out[offset] = (byte) (value & 0xFF);
        out[offset + 1] = (byte) ((value >>> 8) & 0xFF);
        out[offset + 2] = (byte) ((value >>> 16) & 0xFF);
        out[offset + 3] = (byte) ((value >>> 24) & 0xFF);
    }

    private static String ascii(byte[] bytes, int offset) {
        return new String(bytes, offset, 4, StandardCharsets.US_ASCII);
    }

    private static int readUInt16(byte[] bytes, int offset) {
        return (bytes[offset] & 0xFF) | ((bytes[offset + 1] & 0xFF) << 8);
    }

    private static long readUInt32(byte[] bytes, int offset) {
        return ((long) (bytes[offset] & 0xFF))
                | ((long) (bytes[offset + 1] & 0xFF) << 8)
                | ((long) (bytes[offset + 2] & 0xFF) << 16)
                | ((long) (bytes[offset + 3] & 0xFF) << 24);
    }
}
