package com.overdrive.app.safekeep;

import com.overdrive.app.safekeep.dest.Destination;

import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Best-effort old-server cleanup, independent of the engine and request executors. */
final class ConnectionCleanup {
    private static final long BUDGET_MS = 3_000;
    private static final ThreadPoolExecutor worker = new ThreadPoolExecutor(0, 1, 1,
            TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
                Thread t = new Thread(r, "safekeep-connection-cleanup");
                t.setDaemon(true);
                return t;
            });

    private ConnectionCleanup() {}

    static void submit(Destination driver, List<Ledger.Item> sessions) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(BUDGET_MS);
        FutureTask<Void> task = new FutureTask<>(() -> {
            run(sessions, deadline, System::nanoTime, item -> Engine.abandonSession(driver, item));
            return null;
        });
        try {
            worker.execute(task);
        } catch (RejectedExecutionException busy) {
            return; // Do not queue credentials or cleanup behind an unreachable server.
        }
        Thread watchdog = new Thread(() -> {
            try {
                long remaining = Math.max(0, deadline - System.nanoTime());
                task.get(remaining, TimeUnit.NANOSECONDS);
            } catch (TimeoutException | InterruptedException e) {
                task.cancel(true);
            } catch (java.util.concurrent.ExecutionException ignored) {
                // Cleanup is best effort.
            }
        }, "safekeep-connection-cleanup-limit");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    static void run(List<Ledger.Item> sessions, long deadline, LongSupplier clock,
                    Consumer<Ledger.Item> abandon) {
        for (Ledger.Item item : sessions) {
            if (Thread.currentThread().isInterrupted() || deadline - clock.getAsLong() <= 0) return;
            abandon.accept(item);
        }
    }
}
