package com.overdrive.app.genai.voice;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.junit.Test;

public class WavPcmTest {

    @Test
    public void parsesMono22050() {
        short[] pcm = {0, 100, -100, 32767, -32768};
        WavPcm.Decoded decoded = WavPcm.parse(wav(22050, 1, pcm, 0, -1));
        assertEquals(22050, decoded.sampleRate);
        assertArrayEquals(pcm, decoded.pcm);
    }

    @Test
    public void parsesStereo24kDownmixed() {
        short[] stereo = {100, 300, -500, -100, 1000, 2000};
        WavPcm.Decoded decoded = WavPcm.parse(wav(24000, 2, stereo, 0, -1));
        assertEquals(24000, decoded.sampleRate);
        assertArrayEquals(new short[]{200, -300, 1500}, decoded.pcm);
    }

    @Test
    public void skipsListChunkBeforeData() {
        short[] pcm = {10, 20, 30};
        WavPcm.Decoded decoded = WavPcm.parse(wav(16000, 1, pcm, 7, -1));
        assertArrayEquals(pcm, decoded.pcm);
    }

    @Test
    public void acceptsStreamedDataSize() {
        short[] pcm = {1, 2, 3, 4};
        WavPcm.Decoded decoded = WavPcm.parse(wav(16000, 1, pcm, 0, 0xFFFFFFFFL));
        assertArrayEquals(pcm, decoded.pcm);
    }

    @Test
    public void acceptsZeroDataSize() {
        short[] pcm = {1, 2, 3, 4};
        WavPcm.Decoded decoded = WavPcm.parse(wav(16000, 1, pcm, 0, 0));
        assertArrayEquals(pcm, decoded.pcm);
    }

    @Test
    public void acceptsExtensiblePcm() {
        short[] pcm = {0, 300, -300, 1000};
        WavPcm.Decoded decoded = WavPcm.parse(extensibleWav(1, 24000, pcm));
        assertEquals(24000, decoded.sampleRate);
        assertArrayEquals(pcm, decoded.pcm);
    }

    @Test(expected = IllegalArgumentException.class)
    public void refusesExtensibleFloat() {
        WavPcm.parse(extensibleWav(3, 24000, new short[]{0, 0}));
    }

    @Test
    public void rejectsEveryTruncatedPrefix() {
        byte[] full = extensibleWav(1, 16000, new short[]{1, 2, 3, 4});
        for (int len = 0; len <= 60; len++) {
            byte[] cut = Arrays.copyOf(full, len);
            try {
                WavPcm.parse(cut);
                fail("a " + len + " byte prefix must be rejected");
            } catch (IllegalArgumentException expected) {
                // Malformed input is refused, never crashes or loops.
            }
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsNonWav() {
        WavPcm.parse("not a wave file at all".getBytes(StandardCharsets.US_ASCII));
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsEightBit() {
        WavPcm.parse(wav(16000, 1, new short[]{0, 0}, 0, -1, 8));
    }

    @Test
    public void rejectsRatesOutsideTheSpeechRange() {
        for (int rate : new int[]{0, 7_999, 48_001, Integer.MAX_VALUE, -1}) {
            try {
                WavPcm.parse(wav(rate, 1, new short[]{1, 2}, 0, -1));
                fail("a rate of " + rate + " must be rejected");
            } catch (IllegalArgumentException expected) {
                // A header can claim any rate; only speech rates are resampled.
            }
        }
        assertEquals(8_000, WavPcm.parse(wav(8_000, 1, new short[]{1, 2}, 0, -1)).sampleRate);
        assertEquals(48_000, WavPcm.parse(wav(48_000, 1, new short[]{1, 2}, 0, -1)).sampleRate);
    }

    @Test
    public void toLittleEndianRoundTrip() {
        short[] pcm = {0, 1, -1, 32767, -32768};
        byte[] bytes = WavPcm.toLittleEndian(pcm);
        assertEquals(pcm.length * 2, bytes.length);
        // 1 -> 0x01 0x00 ; -1 -> 0xFF 0xFF
        assertEquals(1, bytes[2]);
        assertEquals(0, bytes[3]);
        assertEquals((byte) 0xFF, bytes[4]);
        assertEquals((byte) 0xFF, bytes[5]);
    }

    @Test
    public void encodeWritesACanonicalHeaderThatParsesBack() {
        short[] pcm = {0, 1234, -1234, 32767, -32768};
        byte[] wav = WavPcm.encode(pcm, 16_000);
        assertEquals(44, wav.length - pcm.length * 2);
        WavPcm.Decoded decoded = WavPcm.parse(wav);
        assertEquals(16_000, decoded.sampleRate);
        assertArrayEquals(pcm, decoded.pcm);
    }

    @Test
    public void encodeNullIsAHeaderOnly() {
        byte[] wav = WavPcm.encode(null, 16_000);
        assertEquals(44, wav.length);
        WavPcm.Decoded decoded = WavPcm.parse(wav);
        assertEquals(0, decoded.pcm.length);
        assertEquals(16_000, decoded.sampleRate);
    }

    /** {@code declaredSize} is the data chunk's size field; -1 means the real data length. */
    private static byte[] wav(int rate, int channels, short[] pcm, int listPadding,
                              long declaredSize) {
        return wav(rate, channels, pcm, listPadding, declaredSize, 16);
    }

    private static byte[] wav(int rate, int channels, short[] pcm, int listPadding,
                              long declaredSize, int bits) {
        ByteArrayOutputStream fmt = new ByteArrayOutputStream();
        le16(fmt, 1);
        le16(fmt, channels);
        le32(fmt, rate);
        le32(fmt, rate * channels * bits / 8);
        le16(fmt, channels * bits / 8);
        le16(fmt, bits);

        byte[] dataBytes = pcmBytes(pcm);

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        write(body, "WAVE");
        write(body, "fmt ");
        le32(body, 16);
        write(body, fmt.toByteArray());
        if (listPadding > 0) {
            write(body, "LIST");
            le32(body, listPadding);
            for (int i = 0; i < listPadding; i++) body.write(0x20);
            if ((listPadding & 1) != 0) body.write(0);
        }
        write(body, "data");
        le32(body, declaredSize >= 0 ? declaredSize : dataBytes.length);
        write(body, dataBytes);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        write(out, "RIFF");
        le32(out, body.size() + 4);
        write(out, body.toByteArray());
        return out.toByteArray();
    }

    /** A 40-byte extensible fmt chunk; the sub-format GUID starts at offset 24. */
    private static byte[] extensibleWav(int subFormat, int rate, short[] pcm) {
        byte[] dataBytes = pcmBytes(pcm);
        ByteArrayOutputStream fmt = new ByteArrayOutputStream();
        le16(fmt, 0xFFFE);
        le16(fmt, 1);
        le32(fmt, rate);
        le32(fmt, rate * 2L);
        le16(fmt, 2);
        le16(fmt, 16);
        le16(fmt, 22);   // cbSize
        le16(fmt, 16);   // valid bits
        le32(fmt, 4);    // channel mask
        // GUID: the first two bytes are the format tag, then the fixed tail.
        le16(fmt, subFormat);
        byte[] tail = {0, 0, 0, 0, 0x10, 0, (byte) 0x80, 0, 0, (byte) 0xAA, 0,
                0x38, (byte) 0x9B, 0x71};
        write(fmt, tail);

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        write(body, "WAVE");
        write(body, "fmt ");
        le32(body, fmt.size());
        write(body, fmt.toByteArray());
        write(body, "data");
        le32(body, dataBytes.length);
        write(body, dataBytes);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        write(out, "RIFF");
        le32(out, body.size() + 4);
        write(out, body.toByteArray());
        return out.toByteArray();
    }

    private static byte[] pcmBytes(short[] pcm) {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (short s : pcm) le16(data, s & 0xFFFF);
        return data.toByteArray();
    }

    private static void write(ByteArrayOutputStream out, String ascii) {
        for (int i = 0; i < ascii.length(); i++) out.write(ascii.charAt(i));
    }

    private static void write(ByteArrayOutputStream out, byte[] bytes) {
        out.write(bytes, 0, bytes.length);
    }

    private static void le16(ByteArrayOutputStream out, int value) {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
    }

    private static void le32(ByteArrayOutputStream out, long value) {
        out.write((int) (value & 0xFF));
        out.write((int) ((value >>> 8) & 0xFF));
        out.write((int) ((value >>> 16) & 0xFF));
        out.write((int) ((value >>> 24) & 0xFF));
    }
}
