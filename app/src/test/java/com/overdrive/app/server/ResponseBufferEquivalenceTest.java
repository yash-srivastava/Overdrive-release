package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.Test;

/**
 * The response path's smaller buffers hand the socket the same calls with the same bytes as
 * the BufferedOutputStream(8192) and 1 KB status-line buffer they replaced.
 */
public class ResponseBufferEquivalenceTest {

    /** Every call that reaches the socket stream, with its bytes. */
    private static final class CallLog extends OutputStream {
        final List<String> calls = new ArrayList<>();
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        @Override public void write(int b) {
            calls.add("byte " + (b & 0xff));
            bytes.write(b);
        }

        @Override public void write(byte[] b, int off, int len) {
            calls.add("write " + len + " " + Arrays.hashCode(Arrays.copyOfRange(b, off, off + len)));
            bytes.write(b, off, len);
        }

        @Override public void flush() { calls.add("flush"); }

        @Override public void close() { calls.add("close"); }
    }

    private interface Op { void apply(OutputStream out) throws IOException; }

    private static List<Op> randomOps(Random random, byte[] pool) {
        List<Op> ops = new ArrayList<>();
        int count = 1 + random.nextInt(40);
        for (int i = 0; i < count; i++) {
            int kind = random.nextInt(10);
            if (kind == 0) {
                ops.add(OutputStream::flush);
            } else if (kind <= 2) {
                int value = random.nextInt(256);
                ops.add(out -> out.write(value));
            } else {
                int[] sizes = {0, 1, 17, 300, 1023, 1024, 1025, 4000, 8191, 8192, 8193, 20_000};
                int len = kind <= 5 ? random.nextInt(600) : sizes[random.nextInt(sizes.length)];
                int off = random.nextInt(pool.length - len + 1);
                ops.add(out -> out.write(pool, off, len));
            }
        }
        return ops;
    }

    private static byte[] pool(Random random) {
        byte[] pool = new byte[40_000];
        random.nextBytes(pool);
        return pool;
    }

    @Test public void growingBufferIssuesTheSameSocketCallsAsBufferedOutputStream() throws Exception {
        Random random = new Random(42L);
        byte[] pool = pool(random);
        for (int round = 0; round < 4000; round++) {
            List<Op> ops = randomOps(random, pool);
            CallLog expected = new CallLog();
            CallLog actual = new CallLog();
            try (OutputStream former = new BufferedOutputStream(expected, 8192);
                 OutputStream current = new GrowingBufferedOutputStream(actual)) {
                for (Op op : ops) {
                    op.apply(former);
                    op.apply(current);
                    assertEquals("round " + round, expected.calls, actual.calls);
                }
            }
            assertEquals("round " + round, expected.calls, actual.calls);
            assertTrue(Arrays.equals(expected.bytes.toByteArray(), actual.bytes.toByteArray()));
        }
    }

    @Test public void growingBufferStaysSmallForASmallReplyAndNeverExceedsEightKb() throws Exception {
        Field buf = GrowingBufferedOutputStream.class.getDeclaredField("buf");
        buf.setAccessible(true);
        GrowingBufferedOutputStream small = new GrowingBufferedOutputStream(new CallLog());
        HttpResponse.sendJson(small, "{\"success\":false,\"revoked\":true}");
        assertEquals(GrowingBufferedOutputStream.INITIAL_BYTES, ((byte[]) buf.get(small)).length);

        GrowingBufferedOutputStream large = new GrowingBufferedOutputStream(new CallLog());
        byte[] chunk = new byte[3000];
        for (int i = 0; i < 20; i++) {
            large.write(chunk);
            large.write(7);
            assertTrue(((byte[]) buf.get(large)).length <= GrowingBufferedOutputStream.CAPACITY);
        }
    }

    /** The status-line marker before its buffer started small (verbatim apart from names). */
    private static final class FormerMarker extends FilterOutputStream {
        private static final byte[] PREFIX = "HTTP/1.".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] MARKER = "X-OverDrive: 1\r\n".getBytes(StandardCharsets.US_ASCII);
        private static final int MAX_STATUS_LINE = 1024;

        private byte[] pending = new byte[MAX_STATUS_LINE];
        private int pendingLen;
        private boolean passThrough;
        private int status = -1;

        FormerMarker(OutputStream out) { super(out); }

        @Override public synchronized void write(int b) throws IOException {
            if (passThrough) out.write(b); else feed((byte) b);
        }

        @Override public synchronized void write(byte[] b, int off, int len) throws IOException {
            if (passThrough) {
                out.write(b, off, len);
                return;
            }
            if (off < 0 || len < 0 || len > b.length - off) throw new IndexOutOfBoundsException();
            int i = off;
            int end = off + len;
            while (i < end && !passThrough) feed(b[i++]);
            if (i < end) out.write(b, i, end - i);
        }

        synchronized int status() { return status; }

        @Override public synchronized void flush() throws IOException { out.flush(); }

        @Override public synchronized void close() throws IOException {
            try {
                if (!passThrough) release(false);
            } finally {
                out.close();
            }
        }

        private void feed(byte c) throws IOException {
            pending[pendingLen++] = c;
            if (pendingLen <= PREFIX.length) {
                if (c != PREFIX[pendingLen - 1]) release(false);
            } else if (c == '\n') {
                release(pending[pendingLen - 2] == '\r');
            } else if (pendingLen == MAX_STATUS_LINE) {
                release(false);
            }
        }

        private static int parseStatus(byte[] line, int n) {
            int i = PREFIX.length + 1;
            if (n < i + 4 || line[i] != ' ') return -1;
            int code = 0;
            for (int k = i + 1; k <= i + 3; k++) {
                if (line[k] < '0' || line[k] > '9') return -1;
                code = code * 10 + (line[k] - '0');
            }
            return code;
        }

        private void release(boolean marker) throws IOException {
            byte[] head = pending;
            int n = pendingLen;
            pending = null;
            pendingLen = 0;
            passThrough = true;
            if (marker) status = parseStatus(head, n);
            if (n > 0) out.write(head, 0, n);
            if (marker) out.write(MARKER, 0, MARKER.length);
        }
    }

    private static byte[] randomResponse(Random random) {
        StringBuilder text = new StringBuilder();
        switch (random.nextInt(7)) {
            case 0: text.append("HTTP/1.1 200 OK\r\n"); break;
            case 1: text.append("HTTP/1.0 404 Not Found\n"); break; // bare LF: unmarked
            case 2: { // reason phrases up to past the 1 KB limit
                text.append("HTTP/1.1 400 ");
                int reason = random.nextInt(1100);
                for (int i = 0; i < reason; i++) text.append((char) ('a' + random.nextInt(26)));
                text.append("\r\n");
                break;
            }
            case 3: text.append("HTTP/1.1 2x0 Odd\r\n"); break;
            case 4: text.append("HTTP/2 200\r\n"); break;
            case 5: text.append("SSH-2.0-not-http\r\n"); break;
            default: text.append("HTTP/1.1 503 Service Unavailable\r\n");
        }
        text.append("Content-Type: application/json\r\nContent-Length: 2\r\n\r\n{}");
        return text.toString().getBytes(StandardCharsets.US_ASCII);
    }

    @Test public void markerWritesTheSameBytesAndCallsAsBeforeForAnyResponseAndSplit() throws Exception {
        Random random = new Random(7L);
        for (int round = 0; round < 6000; round++) {
            byte[] response = randomResponse(random);
            CallLog expected = new CallLog();
            CallLog actual = new CallLog();
            FormerMarker former = new FormerMarker(expected);
            MarkerHeaderOutputStream current = new MarkerHeaderOutputStream(actual);
            int offset = 0;
            boolean close = random.nextBoolean();
            int stop = close ? random.nextInt(response.length + 1) : response.length;
            while (offset < stop) {
                int len = Math.min(stop - offset, random.nextBoolean() ? 1 : 1 + random.nextInt(200));
                if (len == 1 && random.nextBoolean()) {
                    former.write(response[offset]);
                    current.write(response[offset]);
                } else {
                    former.write(response, offset, len);
                    current.write(response, offset, len);
                }
                if (random.nextInt(8) == 0) {
                    former.flush();
                    current.flush();
                }
                offset += len;
                assertEquals("round " + round, former.status(), current.status());
                assertEquals("round " + round, expected.calls, actual.calls);
            }
            if (close) {
                former.close();
                current.close();
            }
            assertEquals("round " + round, expected.calls, actual.calls);
            assertTrue(Arrays.equals(expected.bytes.toByteArray(), actual.bytes.toByteArray()));
            assertEquals(former.status(), current.status());
        }
    }
}
