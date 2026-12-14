package com.overdrive.app.surveillance;

import android.media.MediaCodec;

import org.junit.Test;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;

import static org.junit.Assert.*;

public class RecordingStartHistoryTest {
    private static final long FRAME_US = 66_667L;
    private static final long PRIOR_KEY_US = 100_000_000L;
    private static final int PRIOR_PACKETS = 82;
    private static final long PAUSE_US = 25_531_000L;
    private static final long WINDOW_US = 6_000_000L;

    @Test
    public void rejectedOpeningKeyframeCanRequestResyncWithoutReportingStoragePressure() {
        assertTrue(RecordingStartHistory.rejectsInitialVideo(true, PRIOR_KEY_US, PRIOR_KEY_US));
        for (int mask = 0; mask < 8; mask++) {
            boolean spliced = (mask & 1) != 0;
            boolean opening = (mask & 2) != 0;
            boolean recovering = (mask & 4) != 0;
            // Only post-open recovery without a splice counts as a dropped packet.
            assertEquals("state " + mask, mask == 4,
                    RecordingStartHistory.countsRecoveryDrop(spliced, opening, recovering));
        }
    }

    @Test
    public void disabledLaneCannotFlushThePriorClipsRetainedGop() throws Exception {
        H264ByteRingBuffer ring = new H264ByteRingBuffer(1024 * 1024, 6);
        MediaCodec.BufferInfo info = bufferInfo();
        for (int i = 0; i < PRIOR_PACKETS; i++) {
            add(ring, info, PRIOR_KEY_US + i * FRAME_US, (byte) i, i == 0);
        }
        long latest = ring.getLatestPtsUs();
        long resumeFloor = latest + PAUSE_US;

        H264ByteRingBuffer.Cursor previous = open(ring, Long.MIN_VALUE);
        assertNotNull("Without a lane boundary the previous GOP is still eligible", previous);
        assertEquals(PRIOR_PACKETS, previous.remaining());
        assertEquals(PRIOR_KEY_US, previous.getStartPtsUs());
        previous.close();
        assertNull(open(ring, resumeFloor));
        assertEquals(latest, ring.getLatestPtsUs());
        H264ByteRingBuffer.Cursor manual = ring.beginStrongFlushRange(PRIOR_KEY_US, latest);
        assertNotNull("Explicit historical replay still owns the original range", manual);
        assertEquals(PRIOR_PACKETS, manual.remaining());
        manual.close();

        // The old ring does not observe the suspension until the first new output arrives.
        add(ring, info, resumeFloor + FRAME_US, (byte) 90, false);
        assertNull("A resumed P-frame cannot make an earlier keyframe eligible", open(ring, resumeFloor));
        add(ring, info, resumeFloor + 2 * FRAME_US, (byte) 91, true);
        H264ByteRingBuffer.Cursor fresh = open(ring, resumeFloor);
        assertNotNull(fresh);
        assertEquals(1, fresh.remaining());
        assertEquals(resumeFloor + 2 * FRAME_US, fresh.getStartPtsUs());
        fresh.close();
    }

    @Test
    public void lateOutputAndKeyframesAtTheBoundaryDoNotContaminateFreshHistory() throws Exception {
        H264ByteRingBuffer ring = new H264ByteRingBuffer(1024 * 1024, 6);
        MediaCodec.BufferInfo info = bufferInfo();
        long resumeFloor = 101_000_000L;
        add(ring, info, PRIOR_KEY_US, (byte) 1, true);
        add(ring, info, resumeFloor - 1, (byte) 2, true);
        add(ring, info, resumeFloor, (byte) 3, true);
        add(ring, info, resumeFloor + FRAME_US, (byte) 4, false);
        assertNull(open(ring, resumeFloor));

        long firstFreshKey = resumeFloor + 2 * FRAME_US;
        add(ring, info, firstFreshKey, (byte) 5, true);
        add(ring, info, firstFreshKey + FRAME_US, (byte) 6, false);
        for (int attempt = 0; attempt < 2; attempt++) {
            H264ByteRingBuffer.Cursor cursor = open(ring, resumeFloor);
            assertNotNull(cursor);
            assertEquals(firstFreshKey, cursor.getStartPtsUs());
            assertEquals(firstFreshKey + FRAME_US, cursor.getEndPtsUs());
            assertEquals(2, cursor.remaining());
            cursor.close();
        }
        assertNull("A later power-edge floor must still constrain preroll", open(ring, firstFreshKey));
    }

    @Test
    public void continuousLaneKeepsTheDecodableLeadInAndHonorsAnotherReader() throws Exception {
        H264ByteRingBuffer ring = new H264ByteRingBuffer(1024 * 1024, 6);
        MediaCodec.BufferInfo info = bufferInfo();
        assertNull(open(ring, Long.MIN_VALUE));
        add(ring, info, PRIOR_KEY_US, (byte) 1, true);
        add(ring, info, PRIOR_KEY_US + FRAME_US, (byte) 2, false);
        long latest = ring.getLatestPtsUs();
        H264ByteRingBuffer.Cursor cursor = RecordingStartHistory.open(ring, latest, latest, Long.MIN_VALUE);
        assertNotNull(cursor);
        assertEquals(PRIOR_KEY_US, cursor.getStartPtsUs());
        assertEquals(2, cursor.remaining());
        assertNull("The next event must not steal an active cursor", open(ring, Long.MIN_VALUE));
        cursor.close();
    }

    @Test
    public void onlyTheOpeningVideoGateRejectsFramesFromTheSuspendedLane() {
        long floor = PRIOR_KEY_US + PAUSE_US;
        assertTrue(RecordingStartHistory.rejectsInitialVideo(true, floor, floor - 1));
        assertTrue(RecordingStartHistory.rejectsInitialVideo(true, floor, floor));
        assertFalse(RecordingStartHistory.rejectsInitialVideo(true, floor, floor + 1));
        assertFalse(RecordingStartHistory.rejectsInitialVideo(true, Long.MIN_VALUE, PRIOR_KEY_US));
        assertFalse(RecordingStartHistory.rejectsInitialVideo(false, floor, floor - 1));
    }

    private static H264ByteRingBuffer.Cursor open(H264ByteRingBuffer ring, long floor) {
        long latest = ring.getLatestPtsUs();
        long start = latest == Long.MIN_VALUE ? latest : latest - WINDOW_US;
        return RecordingStartHistory.open(ring, start, latest, floor);
    }

    private static void add(H264ByteRingBuffer ring, MediaCodec.BufferInfo info, long pts, byte payload,
            boolean keyframe) {
        info.offset = 0;
        info.size = 1;
        info.presentationTimeUs = pts;
        info.flags = keyframe ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
        ring.add(ByteBuffer.allocate(1).put(0, payload), info);
    }

    private static MediaCodec.BufferInfo bufferInfo() throws Exception {
        Class<?> type = Class.forName("sun.misc.Unsafe");
        Field field = type.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (MediaCodec.BufferInfo) type.getMethod("allocateInstance", Class.class)
                .invoke(field.get(null), MediaCodec.BufferInfo.class);
    }
}
