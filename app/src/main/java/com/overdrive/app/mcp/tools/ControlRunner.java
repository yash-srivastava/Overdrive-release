package com.overdrive.app.mcp.tools;

import com.overdrive.app.server.HttpServer;
import com.overdrive.app.server.StepUpGate;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/**
 * Runs a control command off the {@code /mcp} request thread so a tool answers within its time bound
 * while a slow leg (a BYD cloud command, a power-on wake) finishes. The lock gates are checked on the
 * request thread first; the request's exemption (never true for a remote agent) is carried over with
 * {@link StepUpGate#callWithExemption}, so the router's and the routes' own lock checks still refuse
 * on the worker. One agent command at a time: another call while one runs is {@code busy}, never queued.
 */
final class ControlRunner {

    /** How long a tool waits for the car before answering "still working on it". */
    static final long WAIT_MS = 13_000L;
    /** A command running longer than this no longer blocks the next one (a stuck HAL call). */
    static final long STALE_MS = 120_000L;
    /** Roughly the longest a command takes (a cloud leg), for the busy retry hint. */
    static final long EXPECTED_MS = 45_000L;

    private static final ExecutorService POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "McpControl");
        t.setDaemon(true);
        return t;
    });
    /** Climate, seats, wheel and charge limit: one at a time. */
    static final Slot COMMANDS = new Slot(POOL, STALE_MS);
    /** Locking never waits behind a slow climate start; the router serialises what reaches the car. */
    static final Slot LOCK = new Slot(POOL, STALE_MS);

    private ControlRunner() {}

    /** Request thread only: a climate, seat, wheel or charge-limit command on the shared slot. */
    static <T> ControlFlows.Ran<T> run(Callable<T> work) {
        return hop(COMMANDS, work);
    }

    /** Request thread only: a lock, on its own slot. */
    static <T> ControlFlows.Ran<T> runLock(Callable<T> work) {
        return hop(LOCK, work);
    }

    /** Captures this request's lock exemption on the request thread, then runs {@code work} on the worker. */
    private static <T> ControlFlows.Ran<T> hop(Slot slot, Callable<T> work) {
        // With no caller facts the gate reads "in-process" (exempt); never carry that onto the worker.
        if (HttpServer.callerFacts() == null) {
            return ControlFlows.Ran.failed(new IllegalStateException("no agent request on this thread"));
        }
        final boolean exempt = StepUpGate.captureExemption();
        return slot.<T>run(() -> StepUpGate.callWithExemption(exempt, work), WAIT_MS,
                () -> System.nanoTime() / 1_000_000L);
    }

    /** The one-at-a-time slot. Instances only so tests can use their own. */
    static final class Slot {
        private final ExecutorService pool;
        private final long staleMs;
        private Future<?> running;
        private long startedAtMs;

        Slot(ExecutorService pool, long staleMs) {
            this.pool = pool;
            this.staleMs = staleMs;
        }

        <T> ControlFlows.Ran<T> run(Callable<T> work, long waitMs, LongSupplier clock) {
            Future<T> future;
            synchronized (this) {
                long now = clock.getAsLong();
                if (running != null && !running.isDone() && now - startedAtMs < staleMs) {
                    return ControlFlows.Ran.busy(retryAfterSec(now - startedAtMs));
                }
                future = pool.submit(work);
                running = future;
                startedAtMs = now;
            }
            try {
                return ControlFlows.Ran.done(future.get(waitMs, TimeUnit.MILLISECONDS));
            } catch (TimeoutException e) {
                return ControlFlows.Ran.pending();
            } catch (ExecutionException e) {
                return ControlFlows.Ran.failed(e.getCause() != null ? e.getCause() : e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return ControlFlows.Ran.pending();
            }
        }
    }

    /** Seconds until the running command has most likely finished: 5..60. */
    static long retryAfterSec(long runningForMs) {
        long left = (EXPECTED_MS - Math.max(0L, runningForMs) + 999L) / 1000L;
        return Math.max(5L, Math.min(60L, left));
    }
}
