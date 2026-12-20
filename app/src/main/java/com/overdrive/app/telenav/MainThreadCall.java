package com.overdrive.app.telenav;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A request's work on the main thread (drawing or taking down a card), answered so that the answer
 * matches the screen: work that hasn't started when the wait ends never runs (false), and work that
 * has started is waited for a little longer for its real result. Pure JVM.
 */
final class MainThreadCall {

    /** Posts to the main thread; false when it can't. */
    interface Poster {
        boolean post(Runnable r);
    }

    private MainThreadCall() {}

    /**
     * Null when the work can't be posted; false when it didn't start within {@code waitMs} (and now never
     * will); else its result. Throws when started work doesn't finish within {@code startedWaitMs} more.
     */
    static Boolean call(Poster poster, Callable<Boolean> work, long waitMs, long startedWaitMs) throws Exception {
        final AtomicInteger state = new AtomicInteger(0); // 0 waiting, 1 started, 2 given up
        FutureTask<Boolean> f = new FutureTask<Boolean>(
                () -> state.compareAndSet(0, 1) ? work.call() : Boolean.FALSE);
        if (!poster.post(f)) return null;
        try {
            return f.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException late) {
            if (state.compareAndSet(0, 2)) return Boolean.FALSE;
            return f.get(startedWaitMs, TimeUnit.MILLISECONDS);
        }
    }
}
