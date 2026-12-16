package com.overdrive.app.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
