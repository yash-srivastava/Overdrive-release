package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.Rect;
import android.view.MotionEvent;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** Opening BYD's pull-down from the band: the status bar service first, then a swipe replayed under the band. */
public class PullDownTest {

    /** A fake clock and queue: runs what is due as time moves on. */
    static final class FakeScheduler implements PullDown.Scheduler {
        long now;
        private final List<long[]> at = new ArrayList<>();
        private final List<Runnable> run = new ArrayList<>();

        @Override
        public void post(Runnable r, long delayMs) {
            at.add(new long[] {now + Math.max(0L, delayMs), at.size()});
            run.add(r);
        }

        @Override
        public void cancel(Runnable r) {
            for (int i = run.size() - 1; i >= 0; i--) {
                if (run.get(i) == r) {
                    run.remove(i);
                    at.remove(i);
                }
            }
        }

        @Override
        public long now() {
            return now;
        }

        void advance(long ms) {
            long end = now + ms;
            while (true) {
                int next = -1;
                for (int i = 0; i < at.size(); i++) {
                    if (at.get(i)[0] <= end && (next < 0 || at.get(i)[0] < at.get(next)[0])) next = i;
                }
                if (next < 0) break;
                now = Math.max(now, at.get(next)[0]);
                Runnable r = run.remove(next);
                at.remove(next);
                r.run();
            }
            now = end;
        }
    }

    /** What the car does: the panel opens on expand, on a replayed swipe's UP, or never. */
    static final class Car implements PullDown.Expander, PullDown.Injector, PullDown.Reader, PullDown.Events {
        boolean expandOpens;
        boolean swipeOpens;
        boolean open;
        int expands;
        final List<float[]> injected = new ArrayList<>();
        private float[] pending;

        @Override
        public boolean expand() {
            expands++;
            if (expandOpens) open = true;
            return true;
        }

        @Override
        public MotionEvent make(long downTime, long eventTime, int action, float x, float y) {
            pending = new float[] {action, x, y, eventTime - downTime};
            return null;
        }

        @Override
        public boolean inject(MotionEvent e) {
            injected.add(pending);
            if (swipeOpens && (int) pending[0] == MotionEvent.ACTION_UP) open = true;
            return true;
        }

        @Override
        public int pull() {
            return open ? TopDumps.PULL_OPEN : TopDumps.PULL_CLOSED;
        }
    }

    static final class Outcome implements PullDown.Result {
        final List<String> calls = new ArrayList<>();

        @Override
        public void opened() {
            calls.add("opened");
        }

        @Override
        public void untouchable(boolean on) {
            calls.add("untouchable " + on);
        }

        @Override
        public void failed() {
            calls.add("failed");
        }
    }

    private static final Rect BAND = TopDumps.rect(0, 0, 1920, 84);

    @Test
    public void swipePath_downInTheBandToSixTenths() {
        float[][] p = PullDown.swipePath(700, BAND, 1080);
        assertEquals(10, p.length);
        assertEquals(0f, p[0][0], 0f);
        assertEquals(700f, p[0][1], 0f);
        assertTrue(p[0][2] >= BAND.top && p[0][2] < BAND.bottom);
        assertEquals(42f, p[0][2], 0f);
        for (int i = 1; i < p.length; i++) {
            assertTrue("y never decreases at " + i, p[i][2] >= p[i - 1][2]);
            assertTrue("t never decreases at " + i, p[i][0] >= p[i - 1][0]);
            assertEquals(700f, p[i][1], 0f);
        }
        assertEquals(0.6f * 1080, p[p.length - 1][2], 0.01f);
        assertEquals(160f, p[p.length - 1][0], 0f);
    }

    @Test
    public void swipePath_xStaysOnTheBand() {
        assertEquals(1919f, PullDown.swipePath(5000, BAND, 1080)[0][1], 0f);
        assertEquals(0f, PullDown.swipePath(-3, BAND, 1080)[0][1], 0f);
    }

    @Test
    public void expanderOpensIt_noInjection() {
        FakeScheduler s = new FakeScheduler();
        Car car = new Car();
        car.expandOpens = true;
        Outcome out = new Outcome();
        new PullDown(car, car, car, s, car).open(700, BAND, 1080, out);
        s.advance(5_000L);
        assertEquals(1, car.expands);
        assertEquals(0, car.injected.size());
        assertEquals(List.of("opened"), out.calls);
    }

    @Test
    public void replayOpensIt_untouchableAroundTheSwipe() {
        FakeScheduler s = new FakeScheduler();
        Car car = new Car();
        car.swipeOpens = true;
        Outcome out = new Outcome();
        new PullDown(car, car, car, s, car).open(700, BAND, 1080, out);
        s.advance(5_000L);
        assertEquals(1, car.expands);
        assertEquals(List.of("untouchable true", "untouchable false", "opened"), out.calls);
        assertEquals(10, car.injected.size());
        assertEquals(MotionEvent.ACTION_DOWN, (int) car.injected.get(0)[0]);
        for (int i = 1; i < 9; i++) assertEquals(MotionEvent.ACTION_MOVE, (int) car.injected.get(i)[0]);
        assertEquals(MotionEvent.ACTION_UP, (int) car.injected.get(9)[0]);
        assertEquals(160f, car.injected.get(9)[3], 0f);
    }

    @Test
    public void bothFail_failed() {
        FakeScheduler s = new FakeScheduler();
        Car car = new Car();
        Outcome out = new Outcome();
        new PullDown(car, car, car, s, car).open(700, BAND, 1080, out);
        s.advance(5_000L);
        assertEquals(List.of("untouchable true", "untouchable false", "failed"), out.calls);
        assertEquals(10, car.injected.size());
    }

    @Test
    public void verifiesWithinASecondEachWay() {
        FakeScheduler s = new FakeScheduler();
        Car car = new Car();
        Outcome out = new Outcome();
        new PullDown(car, car, car, s, car).open(700, BAND, 1080, out);
        s.advance(PullDown.VERIFY_MS);
        assertEquals("no replay before the expand's second is up", 0, car.injected.size());
        s.advance(PullDown.SETTLE_MS + 200L);
        assertEquals(10, car.injected.size());
        s.advance(PullDown.VERIFY_MS + 100L);
        assertEquals(List.of("untouchable true", "untouchable false", "failed"), out.calls);
    }

    @Test
    public void afterAReplayWorked_theNextOpenReplaysAtOnce() {
        FakeScheduler s = new FakeScheduler();
        Car car = new Car();
        car.swipeOpens = true;
        PullDown p = new PullDown(car, car, car, s, car);
        p.open(700, BAND, 1080, new Outcome());
        s.advance(5_000L);
        car.open = false;
        car.injected.clear();
        Outcome second = new Outcome();
        p.open(700, BAND, 1080, second);
        s.advance(PullDown.SETTLE_MS + 200L);
        assertEquals("the status bar service didn't open it here: straight to the swipe", 1, car.expands);
        assertEquals(10, car.injected.size());
        s.advance(5_000L);
        assertEquals(List.of("untouchable true", "untouchable false", "opened"), second.calls);
    }

    @Test
    public void replayWaitsForFingerUp() {
        FakeScheduler s = new FakeScheduler();
        Car car = new Car();
        car.swipeOpens = true;
        Outcome out = new Outcome();
        PullDown p = new PullDown(car, car, car, s, car);
        // The swipe that asked for it is still on the band.
        p.fingerDown(true);
        p.open(700, BAND, 1080, out);
        s.advance(3_000L);
        assertEquals(1, car.expands);
        assertEquals("no replayed touch while the finger is down", 0, car.injected.size());
        assertTrue("the band keeps its touches meanwhile: " + out.calls, out.calls.isEmpty());
        p.fingerDown(false);
        assertEquals(List.of("untouchable true"), out.calls);
        assertEquals("still settling before the touch goes down", 0, car.injected.size());
        s.advance(PullDown.SETTLE_MS + 200L);
        assertEquals(10, car.injected.size());
        s.advance(5_000L);
        assertEquals(List.of("untouchable true", "untouchable false", "opened"), out.calls);
    }

    @Test
    public void serviceOpenDoesntWait() {
        FakeScheduler s = new FakeScheduler();
        Car car = new Car();
        car.expandOpens = true;
        Outcome out = new Outcome();
        PullDown p = new PullDown(car, car, car, s, car);
        p.fingerDown(true);
        p.open(700, BAND, 1080, out);
        assertEquals("the status bar service is called at once, the finger down or not", 1, car.expands);
        s.advance(PullDown.STEP_MS + 10L);
        assertEquals(List.of("opened"), out.calls);
        assertEquals(0, car.injected.size());
    }

    @Test
    public void fingerNeverLifts_noReplay_failed() {
        FakeScheduler s = new FakeScheduler();
        Car car = new Car();
        car.swipeOpens = true;
        Outcome out = new Outcome();
        PullDown p = new PullDown(car, car, car, s, car);
        p.fingerDown(true);
        p.open(700, BAND, 1080, out);
        s.advance(PullDown.VERIFY_MS + PullDown.FINGER_WAIT_MS + 100L);
        assertEquals(0, car.injected.size());
        assertEquals(List.of("failed"), out.calls);
        assertTrue(!p.busy());
    }

    @Test
    public void fingerUpBeforeTheReplay_replaysAtOnce() {
        FakeScheduler s = new FakeScheduler();
        Car car = new Car();
        car.swipeOpens = true;
        Outcome out = new Outcome();
        PullDown p = new PullDown(car, car, car, s, car);
        p.fingerDown(true);
        p.open(700, BAND, 1080, out);
        s.advance(200L);
        p.fingerDown(false);
        s.advance(PullDown.VERIFY_MS - 200L + PullDown.SETTLE_MS + 200L);
        assertEquals(10, car.injected.size());
    }

    @Test
    public void cancel_givesTouchesBackAndSaysNothing() {
        FakeScheduler s = new FakeScheduler();
        Car car = new Car();
        Outcome out = new Outcome();
        PullDown p = new PullDown(car, car, car, s, car);
        p.open(700, BAND, 1080, out);
        s.advance(PullDown.VERIFY_MS + PullDown.SETTLE_MS + 40L);
        p.cancel();
        s.advance(5_000L);
        assertEquals(List.of("untouchable true", "untouchable false"), out.calls);
    }

    @Test
    public void openWhileBusy_isIgnored() {
        FakeScheduler s = new FakeScheduler();
        Car car = new Car();
        car.expandOpens = false;
        PullDown p = new PullDown(car, car, car, s, car);
        Outcome first = new Outcome();
        Outcome second = new Outcome();
        p.open(700, BAND, 1080, first);
        p.open(800, BAND, 1080, second);
        s.advance(5_000L);
        assertEquals(1, car.expands);
        assertTrue(second.calls.isEmpty());
        assertEquals(List.of("untouchable true", "untouchable false", "failed"), first.calls);
    }
}
