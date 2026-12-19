package com.overdrive.app.surveillance;

import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class FoveatedExposureTest {
    @Test
    public void bucketsAreIndependentAndExpiryUsesStrictBoundary() {
        FoveatedExposure exposure = new FoveatedExposure();
        exposure.increment(FoveatedExposure.ELIGIBLE);
        exposure.miss(true, true, true);
        exposure.miss(false, true, true);
        exposure.miss(false, false, true);
        exposure.miss(false, false, false);
        exposure.increment(FoveatedExposure.POLL_NULL);
        exposure.increment(FoveatedExposure.POLL_STALE);
        exposure.increment(FoveatedExposure.POLL_HIT);
        exposure.increment(FoveatedExposure.SERVICE_ATTEMPT);
        exposure.increment(FoveatedExposure.SERVICE_ATTEMPT);
        exposure.increment(FoveatedExposure.SERVICE_RETURNED);

        long capture = 1_000_000_000L;
        long stale = 500_000_000L;
        for (long age : new long[]{-1L, stale - 1L, stale, stale + 1L}) {
            exposure.beforeCopy(capture + age, capture, stale);
            exposure.published(capture + age, capture, stale);
        }
        exposure.beforeCopy(capture + stale + 1L, 0L, stale);
        exposure.beforeCopy(capture + stale + 1L, -1L, stale);
        exposure.published(capture + stale + 1L, 0L, stale);
        exposure.published(capture + stale + 1L, -1L, stale);
        exposure.detectorInput(320, 240);
        exposure.detectorInput(640, 480);
        exposure.detectorInput(640, 240);
        exposure.detectorInput(320, 480);

        long seedMax = 250_000_000L;
        exposure.trackerSnapshot(false, -1L, seedMax);
        exposure.trackerSnapshot(false, seedMax + 1L, seedMax);
        exposure.trackerSnapshot(true, Long.MIN_VALUE, seedMax);
        exposure.trackerSnapshot(true, -1L, seedMax);
        exposure.trackerSnapshot(true, 0L, seedMax);
        exposure.trackerSnapshot(true, seedMax - 1L, seedMax);
        exposure.trackerSnapshot(true, seedMax, seedMax);
        exposure.trackerSnapshot(true, seedMax + 1L, seedMax);

        assertEquals("eligible=1 missHeartbeat=1 missNear=1 missProbe=1 missSourceOrCentroid=1 "
                        + "pollNull=1 pollStale=1 pollHit=1 serviceAttempt=2 serviceReturned=1 "
                        + "publishFresh=3 publishExpired=1 publishUnknown=2 detect320x240=1 "
                        + "detect640x480=1 detectOther=2 expiredBeforeCopy=1 "
                        + "trackerSnapshotNoAffine=2 trackerSnapshotUnknownAge=2 "
                        + "trackerSnapshotSeedAge=3 trackerSnapshotTooOld=1",
                exposure.close());
    }

    @Test
    public void concurrentUpdatesAreCountedExactlyBeforeSerializedClose() throws Exception {
        FoveatedExposure exposure = new FoveatedExposure();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> first = workers.submit(() -> incrementMany(exposure, start));
            Future<?> second = workers.submit(() -> incrementMany(exposure, start));
            start.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
            Map<String, Long> counts = parse(exposure.close());
            assertEquals(20_000L, (long) counts.get("pollHit"));
            assertEquals(20_000L, (long) counts.get("serviceAttempt"));
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    public void sealedSessionExcludesLateWorkAndLeavesNextSourceIndependent() throws Exception {
        FoveatedExposure first = new FoveatedExposure();
        FoveatedExposure next = new FoveatedExposure();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CountDownLatch firstUpdate = new CountDownLatch(1);
        CountDownLatch afterClose = new CountDownLatch(1);
        try {
            Future<?> updates = worker.submit(() -> {
                first.increment(FoveatedExposure.ELIGIBLE);
                firstUpdate.countDown();
                assertTrue(afterClose.await(5, TimeUnit.SECONDS));
                first.increment(FoveatedExposure.SERVICE_RETURNED);
                first.detectorInput(640, 480);
                first.trackerSnapshot(true, 0L, 250_000_000L);
                next.trackerSnapshot(true, 250_000_001L, 250_000_000L);
                next.increment(FoveatedExposure.POLL_HIT);
                return null;
            });
            assertTrue(firstUpdate.await(5, TimeUnit.SECONDS));
            Map<String, Long> closed = parse(first.close());
            afterClose.countDown();
            updates.get(5, TimeUnit.SECONDS);
            assertEquals(1L, (long) closed.get("eligible"));
            assertEquals(0L, (long) closed.get("serviceReturned"));
            assertEquals(0L, (long) closed.get("detect640x480"));
            assertEquals(0L, (long) closed.get("trackerSnapshotSeedAge"));
            assertNull(first.close());
            Map<String, Long> active = parse(next.close());
            assertEquals(1L, (long) active.get("pollHit"));
            assertEquals(0L, (long) active.get("eligible"));
            assertEquals(0L, (long) active.get("serviceReturned"));
            assertEquals(1L, (long) active.get("trackerSnapshotTooOld"));
        } finally {
            afterClose.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    public void checkpointsPreserveTotalsAndFinalFormat() {
        long start = 7L;
        FoveatedExposure exposure = new FoveatedExposure(start);
        exposure.increment(FoveatedExposure.ELIGIBLE);
        assertNull(exposure.partial(start - 1));
        assertNull(exposure.partial(start + 29_999_999_999L));
        String first = exposure.partial(start + 30_000_000_000L);
        assertNotNull(first);
        String[] parts = first.split(" ", 3);
        assertTrue(parts[0].matches("arm=[1-9][0-9]*"));
        assertEquals("elapsedMs=30000", parts[1]);
        assertEquals(1L, (long) parse(parts[2]).get("eligible"));
        assertNull(exposure.partial(start + 59_999_999_999L));
        exposure.increment(FoveatedExposure.POLL_HIT);
        String second = exposure.partial(start + 60_000_000_000L);
        String[] next = second.split(" ", 3);
        assertEquals(parts[0], next[0]);
        assertEquals("elapsedMs=60000", next[1]);
        assertEquals(1L, (long) parse(next[2]).get("eligible"));
        assertEquals(1L, (long) parse(next[2]).get("pollHit"));
        assertEquals(next[2], exposure.close());
        assertNull(exposure.partial(start + 90_000_000_000L));
        assertNull(exposure.close());
    }

    @Test
    public void lateMaintenanceNeverCatchesUpOrReusesThePreviousArm() {
        FoveatedExposure previous = new FoveatedExposure(0L);
        FoveatedExposure current = new FoveatedExposure(0L);
        previous.increment(FoveatedExposure.POLL_HIT);
        String old = previous.partial(93_000_000_000L);
        assertNotNull(old);
        assertNull(previous.partial(93_000_000_001L));
        assertNull(previous.partial(123_000_000_000L - 1));
        assertNotNull(previous.partial(123_000_000_000L));
        String fresh = current.partial(93_000_000_000L);
        assertNotNull(fresh);
        assertTrue(!old.split(" ", 2)[0].equals(fresh.split(" ", 2)[0]));
        assertEquals(0L, (long) parse(fresh.split(" ", 3)[2]).get("pollHit"));
        assertEquals(1L, (long) parse(previous.close()).get("pollHit"));
    }

    private static Void incrementMany(FoveatedExposure exposure, CountDownLatch start)
            throws InterruptedException {
        assertTrue(start.await(5, TimeUnit.SECONDS));
        for (int i = 0; i < 10_000; i++) {
            exposure.increment(FoveatedExposure.POLL_HIT);
            exposure.increment(FoveatedExposure.SERVICE_ATTEMPT);
        }
        return null;
    }

    private static Map<String, Long> parse(String summary) {
        assertNotNull(summary);
        Map<String, Long> values = new LinkedHashMap<>();
        for (String field : summary.split(" ")) {
            String[] pair = field.split("=", 2);
            assertNull(values.put(pair[0], Long.parseLong(pair[1])));
        }
        assertEquals(21, values.size());
        return values;
    }
}
