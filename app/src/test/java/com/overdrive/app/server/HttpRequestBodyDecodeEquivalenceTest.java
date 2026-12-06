package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import org.junit.Test;

/**
 * The Content-Length body reader returns exactly what the InputStreamReader-based reader it
 * replaced returned, for any bytes and any read chunking, and fails the same way.
 */
public class HttpRequestBodyDecodeEquivalenceTest {

    /** The reader before it buffered bytes (verbatim apart from names). */
    private static String formerReadUtf8Body(InputStream input, int contentLength) throws IOException {
        if (contentLength < 0) throw new IllegalArgumentException("contentLength");
        if (contentLength == 0) return null;
        FormerLimitedBodyStream limited = new FormerLimitedBodyStream(input, contentLength);
        InputStreamReader decoder = new InputStreamReader(limited, StandardCharsets.UTF_8);
        char[] chars = new char[4096];
        StringBuilder body = new StringBuilder(Math.min(contentLength, 4096));
        int count;
        while ((count = decoder.read(chars, 0, chars.length)) >= 0) {
            if (count > 0) body.append(chars, 0, count);
        }
        if (limited.remaining != 0) {
            throw new HttpRequestHead.HeadException(400, "Incomplete request body");
        }
        return body.toString();
    }

    private static final class FormerLimitedBodyStream extends InputStream {
        private final InputStream input;
        private int remaining;

        FormerLimitedBodyStream(InputStream input, int contentLength) {
            this.input = input;
            this.remaining = contentLength;
        }

        @Override public int read() throws IOException {
            if (remaining == 0) return -1;
            int value = input.read();
            if (value >= 0) remaining--;
            return value;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (offset < 0 || length < 0 || offset > buffer.length - length) {
                throw new IndexOutOfBoundsException();
            }
            if (length == 0) return 0;
            if (remaining == 0) return -1;
            int count = input.read(buffer, offset, Math.min(length, remaining));
            if (count > 0) remaining -= count;
            return count;
        }
    }

    /** Hands out at most a random few bytes per read, like a socket under load. */
    private static final class TricklingStream extends InputStream {
        private final byte[] data;
        private final Random random;
        private final int maxChunk;
        private int position;

        TricklingStream(byte[] data, long seed, int maxChunk) {
            this.data = data;
            this.random = new Random(seed);
            this.maxChunk = maxChunk;
        }

        @Override public int read() {
            return position < data.length ? data[position++] & 0xff : -1;
        }

        @Override public int read(byte[] buffer, int offset, int length) {
            if (length == 0) return 0;
            if (position >= data.length) return -1;
            int count = Math.min(Math.min(length, 1 + random.nextInt(maxChunk)), data.length - position);
            System.arraycopy(data, position, buffer, offset, count);
            position += count;
            return count;
        }
    }

    private interface Reader { String read(InputStream input, int contentLength) throws IOException; }

    private static String outcome(Reader reader, byte[] wire, int contentLength, long seed, int maxChunk)
            throws IOException {
        InputStream input = new TricklingStream(wire, seed, maxChunk);
        try {
            String body = reader.read(input, contentLength);
            // The next byte on the connection is still unread.
            return "body:" + (body == null ? "<null>" : body) + "|next:" + input.read();
        } catch (HttpRequestHead.HeadException rejected) {
            return "rejected:" + rejected.status + ":" + rejected.getMessage();
        }
    }

    private static final String ENVELOPE_ALPHABET = "{\"nonce\":\"a-Z_9\",\"t\":12}\n\t\u0000";

    private static byte[] randomBody(Random random) {
        int kind = random.nextInt(6);
        int[] spans = {64, 20_000, HttpRequestHead.BUFFERED_BODY_MAX_BYTES + 2, 140_000};
        int span = spans[random.nextInt(10) < 6 ? random.nextInt(2) : 2 + random.nextInt(2)];
        int length = span == HttpRequestHead.BUFFERED_BODY_MAX_BYTES + 2
                ? HttpRequestHead.BUFFERED_BODY_MAX_BYTES - 2 + random.nextInt(5) : random.nextInt(span);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (out.size() < length) {
            switch (kind) {
                case 0: // ASCII JSON-ish, the relay envelope's alphabet
                    out.write(ENVELOPE_ALPHABET.charAt(random.nextInt(ENVELOPE_ALPHABET.length())));
                    break;
                case 1: { // valid UTF-8 across 1-4 byte sequences
                    String[] text = {"a", "é", "€", "🚗", "中", "\u0000", "ß"};
                    byte[] b = text[random.nextInt(text.length)].getBytes(StandardCharsets.UTF_8);
                    out.write(b, 0, b.length);
                    break;
                }
                case 2: // arbitrary bytes: malformed, overlong, surrogate and truncated sequences
                    out.write(random.nextInt(256));
                    break;
                case 3: { // malformed sequences the decoders treat differently from String(bytes)
                    int[][] sequences = {{0xED, 0xA0, 0x80}, {0xE0, 0x80, 0x80}, {0xF4, 0x90, 0x80, 0x80},
                            {0xC0, 0xAF}, {0xF0, 0x9F, 0x9A}, {0x80}, {0xFF}, {0xE2, 0x82}};
                    for (int b : sequences[random.nextInt(sequences.length)]) out.write(b);
                    if (random.nextBoolean()) out.write('x');
                    break;
                }
                case 4: // mostly ASCII with one non-ASCII byte somewhere
                    out.write(out.size() == length / 2 ? 0xC3 : 'q');
                    break;
                default: // ASCII ending in a split multi-byte lead
                    out.write(out.size() + 1 == length ? 0xF0 : 'k');
            }
        }
        return out.toByteArray();
    }

    @Test public void anyBodyAnyChunkingDecodesAndFailsLikeTheFormerReader() throws Exception {
        Random random = new Random(20261205L);
        for (int round = 0; round < 1500; round++) {
            byte[] body = randomBody(random);
            // Complete, short (EOF before Content-Length), and followed by another message's byte.
            int declared = body.length;
            int mode = random.nextInt(4);
            if (mode == 1 && body.length > 0) declared = body.length + 1 + random.nextInt(3);
            byte[] wire = body;
            if (mode >= 2) {
                wire = new byte[body.length + 1];
                System.arraycopy(body, 0, wire, 0, body.length);
                wire[body.length] = '!';
            }
            long seed = random.nextLong();
            int maxChunk = 1 + random.nextInt(random.nextBoolean() ? 7 : 9000);
            String expected = outcome(HttpRequestBodyDecodeEquivalenceTest::formerReadUtf8Body,
                    wire, declared, seed, maxChunk);
            String actual = outcome(HttpRequestHead::readUtf8Body, wire, declared, seed, maxChunk);
            assertEquals("round " + round, expected, actual);
        }
    }

    @Test public void decodedTextMatchesForEveryTwoByteSequence() throws Exception {
        // Every lead/continuation pair, alone and between ASCII, through both readers.
        for (int first = 0; first < 256; first++) {
            for (int second = 0; second < 256; second++) {
                byte[] wire = {'a', (byte) first, (byte) second, 'z'};
                String expected = outcome(HttpRequestBodyDecodeEquivalenceTest::formerReadUtf8Body,
                        wire, wire.length, 1L, 4);
                assertEquals(expected, outcome(HttpRequestHead::readUtf8Body, wire, wire.length, 1L, 4));
            }
        }
    }

    private static Object threadBean;
    private static java.lang.reflect.Method allocatedBytesOf;

    /** This thread's allocated bytes on HotSpot (android.jar has no java.lang.management); -1 if unknown. */
    private static long allocatedBytes() {
        try {
            if (allocatedBytesOf == null) {
                Object bean = Class.forName("java.lang.management.ManagementFactory")
                        .getMethod("getThreadMXBean").invoke(null);
                Class<?> type = Class.forName("com.sun.management.ThreadMXBean");
                if (!type.isInstance(bean)) return -1;
                allocatedBytesOf = type.getMethod("getThreadAllocatedBytes", long.class);
                threadBean = bean;
            }
            return (Long) allocatedBytesOf.invoke(threadBean, Thread.currentThread().getId());
        } catch (Exception unavailable) {
            return -1;
        }
    }

    @Test public void aLargeDeclaredLengthReservesNoMoreThanBeforeTheBytesArrive() throws Exception {
        if (allocatedBytes() < 0) return;
        byte[] sent = "{\"x\":1}".getBytes(StandardCharsets.US_ASCII);
        for (int warm = 0; warm < 3; warm++) {
            long before = allocatedBytes();
            try {
                HttpRequestHead.readUtf8Body(new ByteArrayInputStream(sent), 16 * 1024 * 1024);
                fail("A body shorter than its Content-Length is rejected");
            } catch (HttpRequestHead.HeadException expected) {
                assertEquals(400, expected.status);
            }
            long allocated = allocatedBytes() - before;
            assertTrue("allocated " + allocated, allocated < 32 * 1024);
        }
    }

    @Test public void asciiBodyIsReadWithoutTheReaderBuffers() throws Exception {
        if (allocatedBytes() < 0) return;
        StringBuilder envelope = new StringBuilder("{\"timestampMs\":1764950000000,\"nonce\":\"");
        while (envelope.length() < 1400) envelope.append("Zm9vYmFyLWJhei1xdXV4");
        byte[] wire = envelope.append("\"}").toString().getBytes(StandardCharsets.US_ASCII);
        long formerBytes = Long.MAX_VALUE, currentBytes = Long.MAX_VALUE;
        for (int round = 0; round < 20; round++) {
            long before = allocatedBytes();
            formerReadUtf8Body(new ByteArrayInputStream(wire), wire.length);
            long middle = allocatedBytes();
            HttpRequestHead.readUtf8Body(new ByteArrayInputStream(wire), wire.length);
            long after = allocatedBytes();
            formerBytes = Math.min(formerBytes, middle - before);
            currentBytes = Math.min(currentBytes, after - middle);
        }
        // Former: an 8 KB decoder buffer, 8 KB of chars and a builder; now the bytes and the String.
        assertTrue("former " + formerBytes + " current " + currentBytes,
                currentBytes * 3 < formerBytes);
    }
}
