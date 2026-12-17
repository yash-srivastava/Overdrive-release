package com.overdrive.app.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** A hidden Service Mode visit: the one predicate every surface checks, false whenever no hidden visit is active. */
public class ServiceVisitTest {
    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final AtomicReference<JSONObject> section = new AtomicReference<>();
    private volatile boolean sourceThrows;
    private final List<Boolean> seen = new CopyOnWriteArrayList<>();

    @Before
    public void setUp() {
        ServiceVisit.resetForTest();
        ServiceVisit.clockForTest(now::get);
        ServiceVisit.configSourceForTest(() -> {
            if (sourceThrows) throw new IllegalStateException("unreadable");
            return section.get();
        });
    }

    @After
    public void tearDown() {
        ServiceVisit.resetForTest();
    }

    private static JSONObject visit(boolean enabled, boolean hidden, boolean ending, long endsAt) throws Exception {
        return new JSONObject().put("enabled", enabled).put("hidden", hidden).put("ending", ending)
                .put("endsAtEpochMs", endsAt);
    }

    @Test
    public void defaultsWhenNotHidden() {
        assertFalse(ServiceVisit.isHidden());
        assertFalse(ServiceVisit.suppresses(ServiceVisit.KEEP_CABIN_AUDIO));
        assertFalse(ServiceVisit.suppresses(ServiceVisit.KEEP_DASHCAM));
        assertFalse(ServiceVisit.isHiddenInConfig());
    }

    @Test
    public void applyHiddenFiresListenerOnce() {
        ServiceVisit.addListener(seen::add);
        assertTrue(ServiceVisit.apply(true, new JSONObject()));
        assertFalse(ServiceVisit.apply(true, new JSONObject()));
        ServiceVisit.drainForTest();
        assertEquals(List.of(true), seen);
        assertTrue(ServiceVisit.apply(false, null));
        ServiceVisit.drainForTest();
        assertEquals(List.of(true, false), seen);
    }

    @Test
    public void keepDefaults() {
        ServiceVisit.apply(true, new JSONObject());
        assertTrue(ServiceVisit.keeps(ServiceVisit.KEEP_DASHCAM));
        assertFalse(ServiceVisit.keeps(ServiceVisit.KEEP_CABIN_AUDIO));
        assertTrue(ServiceVisit.keeps(ServiceVisit.KEEP_ALERTS));
        assertFalse(ServiceVisit.keeps("x"));
        assertFalse(ServiceVisit.keeps(null));
    }

    @Test
    public void suppressesFollowsKeep() throws Exception {
        ServiceVisit.apply(true, new JSONObject().put(ServiceVisit.KEEP_CABIN_AUDIO, true)
                .put(ServiceVisit.KEEP_DASHCAM, false));
        assertFalse(ServiceVisit.suppresses(ServiceVisit.KEEP_CABIN_AUDIO));
        assertTrue(ServiceVisit.suppresses(ServiceVisit.KEEP_DASHCAM));
        assertFalse(ServiceVisit.suppresses(ServiceVisit.KEEP_ALERTS));
        ServiceVisit.apply(false, null);
        assertFalse("nothing is suppressed outside a hidden visit", ServiceVisit.suppresses(ServiceVisit.KEEP_DASHCAM));
    }

    @Test
    public void applyCopiesKeep() throws Exception {
        JSONObject keep = new JSONObject().put(ServiceVisit.KEEP_CABIN_AUDIO, true);
        ServiceVisit.apply(true, keep);
        keep.put(ServiceVisit.KEEP_CABIN_AUDIO, false);
        assertTrue("a caller's later edit can't change the installed visit", ServiceVisit.keeps(ServiceVisit.KEEP_CABIN_AUDIO));
    }

    @Test
    public void configHiddenRequiresActiveUnexpired() throws Exception {
        long later = now.get() + 60_000L;
        section.set(visit(true, true, false, later));
        assertTrue(ServiceVisit.isHiddenInConfig());

        String[] cases = {"disabled", "partial", "ending", "expired", "missing"};
        for (String c : cases) {
            ServiceVisit.resetForTest();
            ServiceVisit.clockForTest(now::get);
            ServiceVisit.configSourceForTest(section::get);
            switch (c) {
                case "disabled": section.set(visit(false, true, false, later)); break;
                case "partial": section.set(visit(true, false, false, later)); break;
                case "ending": section.set(visit(true, true, true, later)); break;
                case "expired": section.set(visit(true, true, false, now.get())); break;
                default: section.set(null); break;
            }
            assertFalse(c, ServiceVisit.isHiddenInConfig());
        }
    }

    @Test
    public void configKeepIsRead() throws Exception {
        section.set(visit(true, true, false, now.get() + 60_000L)
                .put("keep", new JSONObject().put(ServiceVisit.KEEP_CABIN_AUDIO, true)));
        assertFalse(ServiceVisit.suppressesInConfig(ServiceVisit.KEEP_CABIN_AUDIO));
        assertFalse(ServiceVisit.suppressesInConfig(ServiceVisit.KEEP_DASHCAM));
        assertTrue(ServiceVisit.suppressesInConfig("unknown"));
    }

    @Test
    public void unreadableConfigKeepsLastValue() throws Exception {
        section.set(visit(true, true, false, now.get() + 600_000L));
        assertTrue(ServiceVisit.isHiddenInConfig());
        sourceThrows = true;
        now.addAndGet(ServiceVisit.CONFIG_CACHE_MS + 1);
        assertTrue("a failed read keeps the last good value", ServiceVisit.isHiddenInConfig());
        sourceThrows = false;
        section.set(null);
        now.addAndGet(ServiceVisit.CONFIG_CACHE_MS + 1);
        assertFalse(ServiceVisit.isHiddenInConfig());
    }

    @Test
    public void cacheHoldsTwoSeconds() throws Exception {
        section.set(visit(true, true, false, now.get() + 600_000L));
        assertTrue(ServiceVisit.isHiddenInConfig());
        section.set(null);
        now.addAndGet(ServiceVisit.CONFIG_CACHE_MS - 1);
        assertTrue(ServiceVisit.isHiddenInConfig());
        now.addAndGet(2);
        assertFalse(ServiceVisit.isHiddenInConfig());
    }

    @Test
    public void configTransitionsFireListeners() throws Exception {
        ServiceVisit.addListener(seen::add);
        section.set(visit(true, true, false, now.get() + 600_000L));
        assertTrue(ServiceVisit.isHiddenInConfig());
        section.set(null);
        now.addAndGet(ServiceVisit.CONFIG_CACHE_MS + 1);
        assertFalse(ServiceVisit.isHiddenInConfig());
        ServiceVisit.drainForTest();
        assertEquals(List.of(true, false), seen);
    }

    @Test
    public void appPushIsSeenBeforeTheNextRead() throws Exception {
        ServiceVisit.addListener(seen::add);
        section.set(null);
        assertFalse(ServiceVisit.isHiddenInConfig());
        section.set(visit(true, true, false, now.get() + 600_000L));
        ServiceVisit.applyInApp(true, new JSONObject());
        assertTrue("the push wins inside the cache window", ServiceVisit.isHiddenInConfig());
        ServiceVisit.drainForTest();
        assertEquals(List.of(true), seen);
    }

    @Test
    public void daemonStateIsNotOverriddenByConfig() throws Exception {
        section.set(null);
        ServiceVisit.apply(true, new JSONObject());
        now.addAndGet(ServiceVisit.CONFIG_CACHE_MS + 1);
        assertTrue("the camera daemon's own state is authoritative there", ServiceVisit.isHiddenInConfig());
    }

    // ---- Config reads from several threads ----

    /** A config source whose reads after the first [fast] ones hold until released, answering [then]. */
    private final class SlowSource {
        final CountDownLatch reading = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger reads = new AtomicInteger();

        SlowSource(JSONObject then) {
            ServiceVisit.configSourceForTest(() -> {
                reads.incrementAndGet();
                reading.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                }
                return then;
            });
        }
    }

    /** [call] on its own thread; its answer, which must come within a second. */
    private static <T> T within1s(Callable<T> call) throws Exception {
        FutureTask<T> task = new FutureTask<>(call);
        Thread thread = new Thread(task, "caller");
        thread.setDaemon(true);
        thread.start();
        return task.get(1, TimeUnit.SECONDS);
    }

    private static Thread reader() {
        Thread thread = new Thread(ServiceVisit::isHiddenInConfig, "slow-reader");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    @Test
    public void slowConfigReadDoesNotBlockOtherCallers() throws Exception {
        section.set(visit(true, true, false, now.get() + 600_000L));
        assertTrue(ServiceVisit.isHiddenInConfig());
        // The next read waits on the config file's lock (up to 10 s on the head unit); the visit is over by then.
        SlowSource slow = new SlowSource(null);
        now.addAndGet(ServiceVisit.CONFIG_CACHE_MS + 1);
        Thread reader = reader();
        try {
            assertTrue(slow.reading.await(5, TimeUnit.SECONDS));
            // Another caller meanwhile (the main thread, say): the last value at once, and no second read.
            assertTrue("the last value, at once", within1s(ServiceVisit::isHiddenInConfig));
            assertTrue(within1s(() -> ServiceVisit.suppressesInConfig(ServiceVisit.KEEP_CABIN_AUDIO)));
            assertEquals("one read at a time", 1, slow.reads.get());
        } finally {
            slow.release.countDown();
        }
        reader.join(5_000);
        assertFalse(reader.isAlive());
        assertFalse("the read's answer once it lands", ServiceVisit.isHiddenInConfig());
        assertEquals(1, slow.reads.get());
    }

    @Test
    public void daemonApplyWinsOverAConfigReadInFlight() throws Exception {
        // The camera daemon before ServiceModeManager's first apply: a surface reads the config, which says no visit.
        SlowSource slow = new SlowSource(null);
        Thread reader = reader();
        try {
            assertTrue(slow.reading.await(5, TimeUnit.SECONDS));
            // The manager installs the visit meanwhile: at once, not after the read.
            assertTrue(within1s(() -> ServiceVisit.apply(true, new JSONObject())));
        } finally {
            slow.release.countDown();
        }
        reader.join(5_000);
        assertFalse(reader.isAlive());
        assertTrue("the read that was in flight doesn't overwrite the daemon's state", ServiceVisit.isHidden());
        now.addAndGet(ServiceVisit.CONFIG_CACHE_MS + 1);
        assertTrue(ServiceVisit.isHiddenInConfig());
        assertEquals("and no read follows: the daemon owns its state", 1, slow.reads.get());
    }

    @Test
    public void pushDuringAReadWins() throws Exception {
        // The app process reads a config written before the visit; the daemon's push lands during that read.
        SlowSource slow = new SlowSource(null);
        Thread reader = reader();
        try {
            assertTrue(slow.reading.await(5, TimeUnit.SECONDS));
            within1s(() -> {
                ServiceVisit.applyInApp(true, new JSONObject().put(ServiceVisit.KEEP_CABIN_AUDIO, true));
                return null;
            });
        } finally {
            slow.release.countDown();
        }
        reader.join(5_000);
        assertFalse(reader.isAlive());
        assertTrue("the push is newer than the read that began before it", ServiceVisit.isHidden());
        assertTrue(ServiceVisit.isHiddenInConfig());
        assertTrue(ServiceVisit.keeps(ServiceVisit.KEEP_CABIN_AUDIO));
    }

    @Test
    public void firstReadWaitsForTheReadInFlight() throws Exception {
        // No value yet: a second caller waits for the read under way rather than answer "not hidden" too early.
        SlowSource slow = new SlowSource(visit(true, true, false, now.get() + 600_000L));
        Thread reader = reader();
        assertTrue(slow.reading.await(5, TimeUnit.SECONDS));
        FutureTask<Boolean> second = new FutureTask<>(ServiceVisit::isHiddenInConfig);
        Thread waiting = new Thread(second, "second");
        waiting.setDaemon(true);
        waiting.start();
        Thread.sleep(200);
        assertFalse("still waiting for that read", second.isDone());
        slow.release.countDown();
        assertTrue(second.get(5, TimeUnit.SECONDS));
        reader.join(5_000);
        assertEquals("one read for both", 1, slow.reads.get());
    }

    @Test
    public void resetDrainsPendingListenerCalls() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<Boolean> before = new CopyOnWriteArrayList<>();
        ServiceVisit.addListener(hidden -> {
            before.add(hidden);
            if (!hidden) return;
            inside.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        });
        // One listener call is running (held), and one more is queued behind it, when the reset comes.
        ServiceVisit.apply(true, new JSONObject());
        assertTrue(inside.await(5, TimeUnit.SECONDS));
        ServiceVisit.apply(false, null);
        Thread reset = new Thread(ServiceVisit::resetForTest, "reset");
        reset.start();
        reset.join(300);
        release.countDown();
        reset.join(10_000);
        assertFalse(reset.isAlive());

        // Both calls were delivered before the reset finished: none dropped, none left to run into the next test.
        assertEquals(List.of(true, false), before);
        ServiceVisit.addListener(seen::add);
        ServiceVisit.apply(true, new JSONObject());
        ServiceVisit.drainForTest();
        assertEquals("only what happened after the reset", List.of(true), seen);
    }

    @Test
    public void throwingListenerDoesNotStopOthers() {
        ServiceVisit.addListener(hidden -> { throw new RuntimeException("boom"); });
        ServiceVisit.addListener(seen::add);
        ServiceVisit.apply(true, null);
        ServiceVisit.drainForTest();
        assertEquals(List.of(true), seen);
    }

    @Test
    public void removedListenerIsNotCalled() {
        ServiceVisit.Listener l = seen::add;
        ServiceVisit.addListener(l);
        ServiceVisit.removeListener(l);
        ServiceVisit.apply(true, null);
        ServiceVisit.drainForTest();
        assertTrue(seen.isEmpty());
    }
}
