package com.overdrive.app.telenav;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/** The daemon is told whether a card was drawn or taken down only once that is true on screen. */
public class DeferredNavMainCallTest {

    private static MainThreadCall.Poster later(long delayMs) {
        return r -> {
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException ignored) {
                }
                r.run();
            });
            t.setDaemon(true);
            t.start();
            return true;
        };
    }

    @Test
    public void workThatRunsInTimeAnswers() throws Exception {
        assertEquals(Boolean.TRUE, MainThreadCall.call(r -> { r.run(); return true; }, () -> true, 1000, 1000));
        assertEquals(Boolean.FALSE, MainThreadCall.call(r -> { r.run(); return true; }, () -> false, 1000, 1000));
        assertEquals(Boolean.TRUE, MainThreadCall.call(later(10), () -> true, 2000, 1000));
    }

    @Test
    public void workThatNeverStartedInTimeNeverRuns() throws Exception {
        List<Runnable> queued = new ArrayList<Runnable>();
        AtomicInteger ran = new AtomicInteger();
        Boolean answer = MainThreadCall.call(r -> { queued.add(r); return true; },
                () -> { ran.incrementAndGet(); return true; }, 50, 1000);
        assertEquals(Boolean.FALSE, answer);
        // The main thread gets to it after all: the card is not drawn behind the daemon's back.
        queued.get(0).run();
        assertEquals(0, ran.get());
    }

    @Test
    public void workThatStartsLateIsDropped() throws Exception {
        AtomicInteger ran = new AtomicInteger();
        assertEquals(Boolean.FALSE, MainThreadCall.call(later(300),
                () -> { ran.incrementAndGet(); return true; }, 50, 1000));
        Thread.sleep(500);
        assertEquals(0, ran.get());
    }

    @Test
    public void workAlreadyRunningIsWaitedFor() throws Exception {
        Boolean answer = MainThreadCall.call(later(0), () -> {
            Thread.sleep(700);
            return true;
        }, 250, 3000);
        assertEquals(Boolean.TRUE, answer);
    }

    @Test
    public void workStuckPastTheExtraWaitIsAnError() throws Exception {
        try {
            MainThreadCall.call(later(0), () -> {
                Thread.sleep(3000);
                return true;
            }, 250, 250);
            fail("a stuck main thread must not read as an answer");
        } catch (TimeoutException expected) {
            assertTrue(true);
        }
    }

    @Test
    public void nothingPostedIsNoAnswer() throws Exception {
        AtomicInteger ran = new AtomicInteger();
        assertNull(MainThreadCall.call(r -> false, () -> { ran.incrementAndGet(); return true; }, 50, 50));
        assertFalse(ran.get() > 0);
    }
}
