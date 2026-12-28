package com.overdrive.app.navmap.cluster;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executor;

import static org.junit.Assert.*;

public class WindshieldHudWriterTest {
    private static final class FakeTransport implements WindshieldHudWriter.Transport {
        final List<String> calls = new ArrayList<>();
        boolean taken = true, failClear;
        WindshieldHudWriter writer;
        ClusterGuidanceFrame showDuringClear;

        @Override public boolean turn(ClusterGuidanceFrame frame) {
            calls.add("turn:" + frame.distanceMeters);
            return taken;
        }

        @Override public boolean clear() {
            calls.add("clear");
            // A turn arriving while the clear's reply is awaited.
            if (showDuringClear != null) writer.show(showDuringClear);
            return !failClear && taken;
        }

        int count(String call) {
            int found = 0;
            for (String value : calls) if (value.equals(call)) found++;
            return found;
        }

        String last() { return calls.get(calls.size() - 1); }
    }

    /** Runs nothing until asked, so "before the worker ran" is testable. */
    private static final class QueueExecutor implements Executor {
        private final Deque<Runnable> tasks = new ArrayDeque<>();
        @Override public void execute(Runnable task) { tasks.add(task); }
        void runAll() { while (!tasks.isEmpty()) tasks.remove().run(); }
    }

    private final FakeTransport transport = new FakeTransport();
    private final QueueExecutor worker = new QueueExecutor();
    private final WindshieldHudWriter writer = new WindshieldHudWriter(transport, worker);

    private static ClusterGuidanceFrame frame(int metres) {
        return new ClusterGuidanceFrame("roadsense", 15, metres, "Main St", 1000, 60, 0);
    }

    /** An open HUD with one accepted turn, so a clear is owed. */
    private void showing() {
        transport.writer = writer;
        writer.show(frame(100));
        worker.runAll();
    }

    @Test public void latestFrameWins() {
        writer.show(frame(100));
        writer.show(frame(200));
        worker.runAll();
        assertEquals(1, transport.calls.size());
        assertEquals("turn:200", transport.last());
        assertEquals("showing", writer.status());
    }

    @Test public void aClearBeforeTheFirstSendSendsNothing() {
        writer.show(frame(100));
        writer.clear();
        worker.runAll();
        assertTrue(transport.calls.isEmpty());
        assertEquals("idle", writer.status());
    }

    @Test public void anUnansweredTurnIsStillClearedLater() {
        transport.taken = false;
        writer.show(frame(100));
        worker.runAll();
        assertEquals("not_taken", writer.status());
        transport.taken = true;
        writer.clear();
        worker.runAll();
        assertEquals("clear", transport.last());
        assertEquals("idle", writer.status());
    }

    @Test public void aFailedClearWaitsForTheWatchdog() {
        showing();
        transport.failClear = true;
        writer.clear();
        worker.runAll();
        assertEquals(1, transport.count("clear"));
        assertEquals("clear_failed", writer.status());
        worker.runAll();
        assertEquals(1, transport.count("clear"));
        transport.failClear = false;
        writer.retry();
        worker.runAll();
        assertEquals(2, transport.count("clear"));
        assertEquals("idle", writer.status());
    }

    @Test public void aTurnArrivingDuringAFailedClearIsSentAndNotClearedLater() {
        showing();
        transport.failClear = true;
        transport.showDuringClear = frame(300);
        writer.clear();
        worker.runAll();
        assertEquals("turn:300", transport.last());
        assertEquals(1, transport.count("clear"));
        transport.failClear = false;
        writer.retry();
        worker.runAll();
        assertEquals(1, transport.count("clear"));
        assertEquals("showing", writer.status());
    }

    @Test public void atMostEightAttempts() {
        showing();
        transport.failClear = true;
        writer.clear();
        worker.runAll();
        for (int i = 0; i < 20; i++) {
            writer.retry();
            worker.runAll();
        }
        assertEquals(WindshieldHudWriter.MAX_ATTEMPTS, transport.count("clear"));
    }

    @Test public void aNewShowStopsTheRetries() {
        showing();
        transport.failClear = true;
        writer.clear();
        worker.runAll();
        transport.failClear = false;
        writer.show(frame(300));
        worker.runAll();
        writer.retry();
        worker.runAll();
        assertEquals(1, transport.count("clear"));
        assertEquals("turn:300", transport.last());
        assertEquals("showing", writer.status());
    }

    @Test public void clearWithNothingOwedSendsNothing() {
        writer.clear();
        writer.retry();
        worker.runAll();
        assertTrue(transport.calls.isEmpty());
        assertEquals("idle", writer.status());
    }
}
