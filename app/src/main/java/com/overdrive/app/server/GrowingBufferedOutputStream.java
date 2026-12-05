package com.overdrive.app.server;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * A {@code BufferedOutputStream(out, 8192)} that allocates its 8 KB only for a response that
 * buffers that much: the same writes and flushes reach {@code out} in the same order with the
 * same bytes, from a buffer that starts small and grows. Most daemon replies are small JSON.
 */
final class GrowingBufferedOutputStream extends FilterOutputStream {

    /** BufferedOutputStream's default size, the one the daemon's HTTP replies always used. */
    static final int CAPACITY = 8192;
    static final int INITIAL_BYTES = 1024;

    private byte[] buf = new byte[INITIAL_BYTES];
    private int count;

    GrowingBufferedOutputStream(OutputStream out) {
        super(out);
    }

    private void flushBuffer() throws IOException {
        if (count > 0) {
            out.write(buf, 0, count);
            count = 0;
        }
    }

    // Callers keep needed <= CAPACITY, so the buffer never outgrows a BufferedOutputStream's.
    private void ensure(int needed) {
        if (needed <= buf.length) return;
        int size = buf.length * 2;
        while (size < needed) size *= 2;
        buf = Arrays.copyOf(buf, Math.min(size, CAPACITY));
    }

    @Override
    public synchronized void write(int b) throws IOException {
        if (count >= CAPACITY) flushBuffer();
        ensure(count + 1);
        buf[count++] = (byte) b;
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) throws IOException {
        if (len >= CAPACITY) {
            flushBuffer();
            out.write(b, off, len);
            return;
        }
        if (len > CAPACITY - count) flushBuffer();
        if (len > 0) ensure(count + len);
        System.arraycopy(b, off, buf, count, len);
        count += len;
    }

    @Override
    public synchronized void flush() throws IOException {
        flushBuffer();
        out.flush();
    }
}
