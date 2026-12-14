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
