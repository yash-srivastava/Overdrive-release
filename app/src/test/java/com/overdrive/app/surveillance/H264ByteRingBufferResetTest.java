package com.overdrive.app.surveillance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.media.MediaCodec;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;

import org.junit.Test;

public class H264ByteRingBufferResetTest {
    private static final long OLD_PTS_US = 4_000_000L;
    private static final long NEW_PTS_US = 1_000_000L;

    @Test
    public void explicitResetInvalidatesOldWeakAndStrongReaders() throws Exception {
        verifyStaleRead(false, true);
        verifyStaleRead(true, true);
    }

    @Test
    public void ptsRegressionInvalidatesOldWeakReader() throws Exception {
        verifyStaleRead(false, false);
    }

    @Test
    public void closingAnInvalidatedCursorDoesNotUnpinTheNewSnapshot() throws Exception {
        for (boolean strong : new boolean[] {false, true}) {
            H264ByteRingBuffer ring = new H264ByteRingBuffer(1024 * 1024, 7);
            MediaCodec.BufferInfo info = bufferInfo();
            addKeyframe(ring, info, OLD_PTS_US);
            H264ByteRingBuffer.Cursor old = pin(ring, strong, OLD_PTS_US);
            ring.clear();
            addKeyframe(ring, info, NEW_PTS_US);
            H264ByteRingBuffer.Cursor current = pin(ring, strong, NEW_PTS_US);
            old.close();
            assertNull(ring.beginFlushRange(NEW_PTS_US, NEW_PTS_US));
            current.close();
            pin(ring, strong, NEW_PTS_US).close();
        }
    }

    @Test
    public void strongSnapshotSurvivesPtsRegressionAndRecoversAtNextKeyframe() throws Exception {
        H264ByteRingBuffer ring = new H264ByteRingBuffer(1024 * 1024, 7);
        MediaCodec.BufferInfo info = bufferInfo();
        addKeyframe(ring, info, OLD_PTS_US);
        H264ByteRingBuffer.Cursor old = pin(ring, true, OLD_PTS_US);
        addKeyframe(ring, info, NEW_PTS_US);
        assertEquals(OLD_PTS_US, ring.getLatestPtsUs());
        assertEquals(1, ring.getTotalKeyDrops());
        old.close();
        addKeyframe(ring, info, NEW_PTS_US + 1);
        H264ByteRingBuffer.Cursor current = pin(ring, true, NEW_PTS_US + 1);
        assertEquals(1, current.remaining());
        current.close();
    }

    private static void verifyStaleRead(boolean strong, boolean explicit) throws Exception {
        H264ByteRingBuffer ring = new H264ByteRingBuffer(1024 * 1024, 7);
        MediaCodec.BufferInfo info = bufferInfo();
        addKeyframe(ring, info, OLD_PTS_US);
        H264ByteRingBuffer.Cursor old = pin(ring, strong, OLD_PTS_US);
        if (explicit) ring.clear();
        addKeyframe(ring, info, NEW_PTS_US);
        H264ByteRingBuffer.Cursor current = pin(ring, strong, NEW_PTS_US);
        ByteBuffer output = ByteBuffer.allocate(64);
        assertFalse(old.next(output, info));
        assertTrue(old.aborted());
        assertEquals(0, output.position());
        old.close();
        assertEquals(NEW_PTS_US, current.getStartPtsUs());
        assertNull(ring.beginFlushRange(NEW_PTS_US, NEW_PTS_US));
        current.close();
    }

    private static H264ByteRingBuffer.Cursor pin(H264ByteRingBuffer ring, boolean strong, long pts) {
        H264ByteRingBuffer.Cursor cursor = strong ? ring.beginStrongFlushRange(pts, pts)
                : ring.beginFlushRange(pts, pts);
        assertNotNull(cursor);
        return cursor;
    }

    private static void addKeyframe(H264ByteRingBuffer ring, MediaCodec.BufferInfo info, long pts) {
        info.offset = 0;
        info.size = 64;
        info.flags = MediaCodec.BUFFER_FLAG_KEY_FRAME;
        info.presentationTimeUs = pts;
        ring.add(ByteBuffer.allocate(64), info);
    }

    private static MediaCodec.BufferInfo bufferInfo() throws Exception {
        Class<?> type = Class.forName("sun.misc.Unsafe");
        Field field = type.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (MediaCodec.BufferInfo) type.getMethod("allocateInstance", Class.class)
                .invoke(field.get(null), MediaCodec.BufferInfo.class);
    }
}
