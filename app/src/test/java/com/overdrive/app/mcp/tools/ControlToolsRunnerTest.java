package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** The control worker: bounded waits, one command at a time, never a queue of stale commands. */
public class ControlToolsRunnerTest {

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final CountDownLatch release = new CountDownLatch(1);

    @After
    public void stop() {
        release.countDown();
        pool.shutdownNow();
    }

    @Test
    public void aFinishedCommandAnswersItsValue() throws Exception {
        ControlRunner.Slot slot = new ControlRunner.Slot(pool, ControlRunner.STALE_MS);
        ControlFlows.Ran<String> ran = slot.<String>run(() -> "done", 2_000L, System::currentTimeMillis);
        assertEquals("done", ran.value);
        assertFalse(ran.busy);
        assertFalse(ran.pending);
        assertNull(ran.error);
    }

    @Test
    public void aCommandStillRunningAtTheDeadlineIsPendingAndTheNextOneIsBusyNotQueued() throws Exception {
        ControlRunner.Slot slot = new ControlRunner.Slot(pool, ControlRunner.STALE_MS);
        AtomicInteger started = new AtomicInteger();
        ControlFlows.Ran<String> first = slot.<String>run(() -> {
            started.incrementAndGet();
            release.await(5, TimeUnit.SECONDS);
            return "first";
        }, 50L, System::currentTimeMillis);
        assertTrue(first.pending);

        ControlFlows.Ran<String> second = slot.<String>run(() -> {
            started.incrementAndGet();
            return "second";
        }, 50L, System::currentTimeMillis);
        assertTrue(second.busy);
        assertTrue(second.retryAfterSec >= 5 && second.retryAfterSec <= 60);

        release.countDown();
        ControlFlows.Ran<String> third = null;
        for (int i = 0; i < 200; i++) {
            third = slot.<String>run(() -> "third", 1_000L, System::currentTimeMillis);
            if (!third.busy) break;
            Thread.sleep(10);
        }
        assertEquals("third", third.value);
        assertEquals("the busy command never ran", 1, started.get());
    }

    @Test
    public void aCommandThatThrowsIsAnErrorWithItsCause() throws Exception {
        ControlRunner.Slot slot = new ControlRunner.Slot(pool, ControlRunner.STALE_MS);
        ControlFlows.Ran<String> ran = slot.<String>run(() -> {
            throw new IllegalStateException("boom");
        }, 2_000L, System::currentTimeMillis);
        assertTrue(ran.error instanceof IllegalStateException);
        assertNull(ran.value);
    }

    @Test
    public void aStuckCommandStopsBlockingAfterTheStaleWindow() throws Exception {
        AtomicLong now = new AtomicLong(1_000_000L);
        ControlRunner.Slot slot = new ControlRunner.Slot(pool, 120_000L);
        assertTrue(slot.<String>run(() -> {
            release.await(5, TimeUnit.SECONDS);
            return "stuck";
        }, 20L, now::get).pending);
        now.addAndGet(119_000L);
        assertTrue(slot.<String>run(() -> "early", 20L, now::get).busy);
        now.addAndGet(2_000L);
        assertEquals("late", slot.<String>run(() -> "late", 2_000L, now::get).value);
    }

    @Test
    public void lockHasItsOwnSlotSoASlowClimateStartNeverMakesItBusy() throws Exception {
        assertFalse(ControlRunner.LOCK == ControlRunner.COMMANDS);
        try {
            assertTrue(ControlRunner.COMMANDS.<String>run(() -> {
                release.await(5, TimeUnit.SECONDS);
                return "climate";
            }, 20L, System::currentTimeMillis).pending);
            assertTrue(ControlRunner.COMMANDS.<String>run(() -> "seat", 20L, System::currentTimeMillis).busy);
            ControlFlows.Ran<String> lock = ControlRunner.LOCK.<String>run(() -> "locked", 2_000L,
                    System::currentTimeMillis);
            assertFalse(lock.busy);
            assertEquals("locked", lock.value);
        } finally {
            release.countDown();
        }
    }

    @Test
    public void theBusyHintCoversTheRestOfACloudLegWithinBounds() {
        assertEquals(45, ControlRunner.retryAfterSec(0L));
        assertEquals(35, ControlRunner.retryAfterSec(10_000L));
        assertEquals(5, ControlRunner.retryAfterSec(44_000L));
        assertEquals(5, ControlRunner.retryAfterSec(300_000L));
        assertEquals(45, ControlRunner.retryAfterSec(-5L));
        assertTrue(ControlRunner.WAIT_MS < 15_000L);
    }
}
