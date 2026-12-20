package com.overdrive.app.mcp;

import static com.overdrive.app.mcp.McpRateLimiter.BUCKET_AUTH_FAIL;
import static com.overdrive.app.mcp.McpRateLimiter.BUCKET_CAMERA;
import static com.overdrive.app.mcp.McpRateLimiter.BUCKET_CAMERA_WAKE;
import static com.overdrive.app.mcp.McpRateLimiter.BUCKET_CAR;
import static com.overdrive.app.mcp.McpRateLimiter.BUCKET_CONTROL;
import static com.overdrive.app.mcp.McpRateLimiter.BUCKET_READ;
import static com.overdrive.app.mcp.McpRateLimiter.KEY_CAR;
import static com.overdrive.app.mcp.McpRateLimiter.acquire;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Token buckets: the burst, the refill, the wait they report, and their bounds. */
public class McpRateLimiterTest {

    private static final long T = 1_000_000L;

    @Before
    public void setUp() {
        McpRateLimiter.resetForTest();
    }

    @After
    public void tearDown() {
        McpRateLimiter.resetForTest();
    }

    /** How many of {@code tries} calls at {@code at} were allowed. */
    private static int spend(String key, String bucket, long at, int tries) {
        int allowed = 0;
        for (int i = 0; i < tries; i++) {
            if (acquire(key, bucket, at) == 0L) allowed++;
        }
        return allowed;
    }

    @Test
    public void readAllowsTwentyAtOnceThenOneASecond() {
        assertEquals(20, spend("tok", BUCKET_READ, T, 25));
        assertEquals("a full second to the next", 1_000L, acquire("tok", BUCKET_READ, T));
        assertEquals(500L, acquire("tok", BUCKET_READ, T + 500));
        assertEquals(0L, acquire("tok", BUCKET_READ, T + 1_000));
        assertEquals(1_000L, acquire("tok", BUCKET_READ, T + 1_000));
        // A long pause refills to the burst, never beyond it.
        assertEquals(20, spend("tok", BUCKET_READ, T + 3_600_000L, 30));
    }

    @Test
    public void sustainedReadRateIsSixtyAMinute() {
        int allowed = 0;
        for (long at = T; at < T + 60_000L; at += 100L) {
            if (acquire("tok", BUCKET_READ, at) == 0L) allowed++;
        }
        // The burst of 20, then one a second for the minute.
        assertTrue("allowed " + allowed, allowed >= 79 && allowed <= 80);
    }

    @Test
    public void eachBucketHasItsLimit() {
        assertEquals(4, spend("tok", BUCKET_CONTROL, T, 10));
        assertEquals(5_000L, acquire("tok", BUCKET_CONTROL, T));
        assertEquals(3, spend("tok", BUCKET_CAMERA, T, 10));
        assertEquals(10_000L, acquire("tok", BUCKET_CAMERA, T));
        assertEquals(1, spend(KEY_CAR, BUCKET_CAMERA_WAKE, T, 3));
        assertEquals(120_000L, acquire(KEY_CAR, BUCKET_CAMERA_WAKE, T));
        assertEquals(60_000L, acquire(KEY_CAR, BUCKET_CAMERA_WAKE, T + 60_000L));
        assertEquals(0L, acquire(KEY_CAR, BUCKET_CAMERA_WAKE, T + 120_000L));
        assertEquals(60, spend(KEY_CAR, BUCKET_CAR, T, 100));
        assertEquals(250L, acquire(KEY_CAR, BUCKET_CAR, T));
        assertEquals(20, spend(KEY_CAR, BUCKET_AUTH_FAIL, T, 30));
        assertEquals(3_000L, acquire(KEY_CAR, BUCKET_AUTH_FAIL, T));

        assertEquals(60, McpRateLimiter.perMinute(BUCKET_READ));
        assertEquals(12, McpRateLimiter.perMinute(BUCKET_CONTROL));
        assertEquals(6, McpRateLimiter.perMinute(BUCKET_CAMERA));
        assertEquals(240, McpRateLimiter.perMinute(BUCKET_CAR));
        assertEquals(20, McpRateLimiter.perMinute(BUCKET_AUTH_FAIL));
        assertEquals(20, McpRateLimiter.burst(BUCKET_READ));
        assertEquals(0, McpRateLimiter.perMinute("nope"));
    }

    @Test
    public void keysAndBucketsAreSeparate() {
        assertEquals(4, spend("a", BUCKET_CONTROL, T, 10));
        assertEquals("another token", 4, spend("b", BUCKET_CONTROL, T, 10));
        assertEquals("another bucket", 20, spend("a", BUCKET_READ, T, 30));
    }

    @Test
    public void aRefusedCallSpendsNothing() {
        assertEquals(4, spend("tok", BUCKET_CONTROL, T, 4));
        for (int i = 0; i < 50; i++) assertTrue(acquire("tok", BUCKET_CONTROL, T + 100) > 0L);
        assertEquals(0L, acquire("tok", BUCKET_CONTROL, T + 5_000L));
    }

    @Test
    public void aClockSetBackEarnsNothing() {
        assertEquals(4, spend("tok", BUCKET_CONTROL, T + 50_000L, 4));
        assertEquals("nothing earned going back", 5_000L, acquire("tok", BUCKET_CONTROL, T));
        assertEquals("counts on from the new time", 0L, acquire("tok", BUCKET_CONTROL, T + 5_000L));
    }

    @Test
    public void unknownBucketsGetTheStrictestLimit() {
        assertFalse(McpRateLimiter.knownBucket("photos"));
        assertTrue(McpRateLimiter.knownBucket(BUCKET_CAMERA));
        assertEquals(3, spend("tok", "photos", T, 10));
        assertEquals(10_000L, acquire("tok", "photos", T));
        assertEquals("null bucket and key never throw", 3, spend(null, null, T, 10));
    }

    @Test
    public void retryAfterIsWholeSecondsAtLeastOne() {
        assertEquals(1L, McpRateLimiter.retryAfterSec(0L));
        assertEquals(1L, McpRateLimiter.retryAfterSec(1L));
        assertEquals(1L, McpRateLimiter.retryAfterSec(1_000L));
        assertEquals(2L, McpRateLimiter.retryAfterSec(1_001L));
        assertEquals(120L, McpRateLimiter.retryAfterSec(120_000L));
    }

    @Test
    public void memoryIsBounded() {
        for (int i = 0; i < McpRateLimiter.MAX_KEYS + 300; i++) {
            acquire("tok" + i, BUCKET_READ, T + i);
        }
        assertTrue(McpRateLimiter.sizeForTest() <= McpRateLimiter.MAX_KEYS);
        // The most recent key keeps its spent call.
        String last = "tok" + (McpRateLimiter.MAX_KEYS + 299);
        assertEquals(19, spend(last, BUCKET_READ, T + McpRateLimiter.MAX_KEYS + 299, 30));
    }

    @Test
    public void fullBucketsAreDroppedBeforeASpentOne() {
        // "busy" is the least recently used key, but it has spent its calls; the others refilled long ago.
        assertEquals(4, spend("busy", BUCKET_CONTROL, T, 4));
        for (int i = 0; i < McpRateLimiter.MAX_KEYS - 1; i++) {
            acquire("idle" + i, BUCKET_READ, T - 600_000L);
        }
        acquire("new", BUCKET_READ, T);
        assertTrue(McpRateLimiter.sizeForTest() <= McpRateLimiter.MAX_KEYS);
        assertTrue("busy kept its spent calls", acquire("busy", BUCKET_CONTROL, T) > 0L);
    }

    @Test
    public void concurrentCallersNeverOverspend() throws Exception {
        final java.util.concurrent.atomic.AtomicInteger allowed = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        Thread[] threads = new Thread[16];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    return;
                }
                for (int j = 0; j < 50; j++) {
                    if (acquire("tok", BUCKET_READ, T) == 0L) allowed.incrementAndGet();
                }
            });
            threads[i].start();
        }
        start.countDown();
        for (Thread t : threads) t.join(10_000L);
        assertEquals(20, allowed.get());
    }

    @Test
    public void nowIsMonotonic() {
        long a = McpRateLimiter.nowMs();
        long b = McpRateLimiter.nowMs();
        assertTrue(b >= a);
    }
}
