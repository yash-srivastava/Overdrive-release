package com.overdrive.app.rails.bar;

import android.graphics.Rect;
import android.os.Handler;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Opens BYD's pull-down for a downward swipe on the top band. First through the status bar service
 * ({@code IStatusBarService.expandNotificationsPanel}), checked within {@link #VERIFY_MS}; if the panel doesn't show
 * (a BYD car whose own panel that call doesn't open), the swipe is replayed to BYD's status bar under the band, the
 * band untouchable meanwhile, and checked again. Neither: {@link Result#failed}.
 *
 * <p>The replay waits for the finger that swiped to lift ({@link #fingerDown}): injected touches would start a gesture
 * of another device, which the dispatcher takes while the finger's own stream still goes to the band. The service's call
 * goes at once either way. A finger still down after {@link #FINGER_WAIT_MS} gets no replay: the open failed.
 *
 * <p>Once the service has failed and a replay worked, later opens replay at once (no second wasted). One attempt at a
 * time; another open meanwhile is ignored. The bar's state thread ({@link Handler}); a fake clock in tests.
 */
final class PullDown {
    /** How long each way gets to show the panel. */
    static final long VERIFY_MS = 1_000L;
    /** How often the panel's window is read meanwhile. */
    static final long STEP_MS = 250L;
    /** The band untouchable this long before the replayed touch goes down (the input window list follows a frame later). */
    static final long SETTLE_MS = 150L;
    /** After the replayed touch lifts, the band takes touches again this long later. */
    static final long RELEASE_MS = 50L;
    /** How long the replay waits for the finger on the band to lift. */
    static final long FINGER_WAIT_MS = 10_000L;
    private static final int MOVES = 8;
    private static final float SWIPE_MS = 160f;
    private static final float END_OF_SCREEN = 0.6f;

    /** {@code IStatusBarService.expandNotificationsPanel}; false when the call failed. */
    interface Expander {
        boolean expand();
    }

    /** Injects one touch, as core injects keys; false when it was refused. */
    interface Injector {
        boolean inject(MotionEvent e);
    }

    /** The pull-down window's state now ({@code TopDumps.PULL_*}). */
    interface Reader {
        int pull();
    }

    /** What became of one open. */
    interface Result {
        void opened();

        /** The band passes touches to BYD's status bar under it (true), or takes them again (false). */
        void untouchable(boolean on);

        void failed();
    }

    /** Time and delays: the state thread's handler in core, a fake clock in tests. */
    interface Scheduler {
        void post(@NonNull Runnable r, long delayMs);

        void cancel(@NonNull Runnable r);

        long now();
    }

    /** Builds one touch of the replay ({@code MotionEvent.obtain} is a stub on the JVM). */
    interface Events {
        @Nullable
        MotionEvent make(long downTime, long eventTime, int action, float x, float y);
    }

    private final Expander expander;
    private final Injector injector;
    private final Reader reader;
    private final Scheduler scheduler;
    private final Events events;
    @Nullable private Attempt current;
    /** Whether the status bar service opens this car's panel: unknown until an open showed it one way or the other. */
    @Nullable private Boolean expandOpens;
    /** A gesture is under way on the band (its DOWN seen, not yet its UP or CANCEL). */
    private boolean fingerDown;

    PullDown(@NonNull Expander expander, @NonNull Injector injector, @NonNull Reader reader, @NonNull Handler handler) {
        this(expander, injector, reader, handlerScheduler(handler), PullDown::touch);
    }

    PullDown(@NonNull Expander expander, @NonNull Injector injector, @NonNull Reader reader,
            @NonNull Scheduler scheduler, @NonNull Events events) {
        this.expander = expander;
        this.injector = injector;
        this.reader = reader;
        this.scheduler = scheduler;
        this.events = events;
    }

    /** Opens the pull-down for a swipe at x (display px) on band; displayH is the display's height. */
    void open(int x, @NonNull Rect band, int displayH, @NonNull Result r) {
        if (current != null) return;
        Attempt a = new Attempt(x, TopDumps.copy(band), displayH, r);
        current = a;
        a.start();
    }

    /** Stops an attempt under way: the band takes touches again, and the result hears nothing more. */
    void cancel() {
        Attempt a = current;
        current = null;
        if (a != null) a.cancel();
    }

    boolean busy() {
        return current != null;
    }

    /** The band's touch stream: a gesture went down (true), or ended with its UP or CANCEL (false). */
    void fingerDown(boolean down) {
        fingerDown = down;
        Attempt a = current;
        if (!down && a != null) a.lifted();
    }

    /**
     * The replayed swipe, rows of {t ms, x, y}: down at x on the band's middle, {@value #MOVES} moves to six tenths
     * of the display's height over 160 ms, and up there.
     */
    @NonNull
    static float[][] swipePath(int x, @NonNull Rect band, int displayH) {
        float px = Math.max(band.left, Math.min(x, band.right - 1));
        float y0 = (band.top + band.bottom) / 2;
        float y1 = Math.max(y0, END_OF_SCREEN * displayH);
        float[][] rows = new float[MOVES + 2][];
        rows[0] = new float[] {0f, px, y0};
        for (int i = 1; i <= MOVES; i++) {
            rows[i] = new float[] {SWIPE_MS * i / MOVES, px, y0 + (y1 - y0) * i / MOVES};
        }
        rows[MOVES + 1] = new float[] {SWIPE_MS, px, y1};
        return rows;
    }

    private void finish(Attempt a) {
        if (current == a) current = null;
    }

    private final class Attempt implements Runnable {
        private static final int EXPANDING = 0;
        private static final int SWIPING = 1;
        private static final int RELEASING = 2;
        private static final int REPLAYED = 3;
        /** The replay waits for the finger on the band to lift. */
        private static final int WAITING = 4;

        private final int x;
        private final Rect band;
        private final int displayH;
        private final Result result;
        private int stage;
        private boolean expandTried;
        private long until;
        private float[][] path;
        private int row;
        private long downTime;
        private boolean untouchable;
        private boolean done;

        Attempt(int x, Rect band, int displayH, Result result) {
            this.x = x;
            this.band = band;
            this.displayH = displayH;
            this.result = result;
        }

        void start() {
            if (Boolean.FALSE.equals(expandOpens)) {
                replay();
                return;
            }
            expandTried = true;
            try {
                expander.expand();
            } catch (Throwable ignored) {
                // Counted as not opened: the replay follows.
            }
            stage = EXPANDING;
            until = scheduler.now() + VERIFY_MS;
            scheduler.post(this, STEP_MS);
        }

        private void replay() {
            if (fingerDown) {
                stage = WAITING;
                scheduler.post(this, FINGER_WAIT_MS);
                return;
            }
            swipe();
        }

        /** The finger lifted: the replay goes now, if it was waiting for that. */
        void lifted() {
            if (done || stage != WAITING) return;
            scheduler.cancel(this);
            swipe();
        }

        private void swipe() {
            stage = SWIPING;
            untouchable = true;
            result.untouchable(true);
            path = swipePath(x, band, displayH);
            row = 0;
            downTime = scheduler.now() + SETTLE_MS;
            scheduler.post(this, SETTLE_MS);
        }

        @Override
        public void run() {
            if (done) return;
            switch (stage) {
                case EXPANDING:
                    if (isOpen()) {
                        expandOpens = Boolean.TRUE;
                        end(true);
                    } else if (scheduler.now() >= until) {
                        replay();
                    } else {
                        scheduler.post(this, Math.min(STEP_MS, until - scheduler.now()));
                    }
                    return;
                case SWIPING:
                    inject(path[row]);
                    row++;
                    if (row < path.length) {
                        scheduler.post(this, Math.max(0L, (long) (path[row][0] - path[row - 1][0])));
                    } else {
                        stage = RELEASING;
                        until = scheduler.now() + VERIFY_MS;
                        scheduler.post(this, RELEASE_MS);
                    }
                    return;
                case RELEASING:
                    untouchable = false;
                    result.untouchable(false);
                    stage = REPLAYED;
                    scheduler.post(this, Math.max(0L, STEP_MS - RELEASE_MS));
                    return;
                case REPLAYED:
                    if (isOpen()) {
                        if (expandTried) expandOpens = Boolean.FALSE;
                        end(true);
                    } else if (scheduler.now() >= until) {
                        end(false);
                    } else {
                        scheduler.post(this, Math.min(STEP_MS, until - scheduler.now()));
                    }
                    return;
                case WAITING:
                    // The finger never lifted: no swipe over it. Opened meanwhile (the user's own way)? Fine too.
                    end(isOpen());
                    return;
                default:
                    break;
            }
        }

        private void inject(float[] r) {
            int action = row == 0 ? MotionEvent.ACTION_DOWN
                    : row == path.length - 1 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            MotionEvent e = null;
            try {
                e = events.make(downTime, downTime + (long) r[0], action, r[1], r[2]);
                injector.inject(e);
            } catch (Throwable ignored) {
                // A refused touch: the check after the swipe tells.
            } finally {
                if (e != null) e.recycle();
            }
        }

        private boolean isOpen() {
            try {
                return reader.pull() == TopDumps.PULL_OPEN;
            } catch (Throwable unreadable) {
                return false;
            }
        }

        private void end(boolean opened) {
            done = true;
            finish(this);
            if (opened) result.opened(); else result.failed();
        }

        void cancel() {
            if (done) return;
            done = true;
            scheduler.cancel(this);
            if (untouchable) {
                untouchable = false;
                result.untouchable(false);
            }
        }
    }

    // ── Core's own ───────────────────────────────────────────────────────────────────────────────────────────────

    private static Scheduler handlerScheduler(Handler h) {
        return new Scheduler() {
            @Override
            public void post(@NonNull Runnable r, long delayMs) {
                h.postDelayed(r, delayMs);
            }

            @Override
            public void cancel(@NonNull Runnable r) {
                h.removeCallbacks(r);
            }

            @Override
            public long now() {
                return SystemClock.uptimeMillis();
            }
        };
    }

    /** One touchscreen touch on display 0, as the shell's input command makes them. */
    @NonNull
    private static MotionEvent touch(long downTime, long eventTime, int action, float x, float y) {
        MotionEvent e = MotionEvent.obtain(downTime, eventTime, action, x, y, 1f, 1f, 0, 1f, 1f, 0, 0);
        e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        BarSystem.onDisplayZero(e);
        return e;
    }
}
