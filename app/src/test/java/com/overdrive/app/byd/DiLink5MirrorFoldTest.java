package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/** The DiLink 5 mirror fold as a button press: press, hold, release, then read the position. */
public class DiLink5MirrorFoldTest {

    @Test
    public void foldPressesReleasesAndFolds() {
        FakeCar car = new FakeCar(2);
        car.positionAfterPress = 1;
        assertTrue(DiLink5MirrorFold.run(car, true));
        // The clearing release before the press goes through send; the release after the
        // press goes through release() so it reaches the car past the deadline.
        assertEquals(list(0, 1), car.sends);
        assertEquals(list(0), car.releases);
        assertEquals(list(350L, 350L, 250L), car.pauses);
    }

    @Test
    public void unfoldPressesTwo() {
        FakeCar car = new FakeCar(1);
        car.positionAfterPress = 2;
        assertTrue(DiLink5MirrorFold.run(car, false));
        assertEquals(list(0, 2), car.sends);
        assertEquals(list(0), car.releases);
    }

    @Test
    public void aPositionThatFollowsEndsThePolling() {
        FakeCar car = new FakeCar(2);
        car.positionAfterPress = 1;
        car.pollsUntilFollowed = 2;
        assertTrue(DiLink5MirrorFold.run(car, true));
        assertEquals(2, car.polls);
    }

    @Test
    public void aPositionThatDoesNotMoveFailsAfterTheWait() {
        FakeCar car = new FakeCar(2);
        car.positionAfterPress = 2;
        assertFalse(DiLink5MirrorFold.run(car, true));
        assertEquals(5000L, car.polledMs());
        assertEquals(DiLink5MirrorFold.CONFIRM_MS / DiLink5MirrorFold.POLL_MS,
                (long) car.polls);
    }

    @Test
    public void anUnreadablePositionStopsAfterOnePollAndCountsAsSent() {
        for (Object position : new Object[] {null, 0, -10, "no signal"}) {
            FakeCar car = new FakeCar(2);
            car.positionAfterPress = position;
            assertTrue("position " + position, DiLink5MirrorFold.run(car, true));
            assertEquals("position " + position, 1, car.polls);
        }
    }

    @Test
    public void blockedBeforeThePressSendsNothing() {
        FakeCar car = new FakeCar(2);
        car.blockAfterChecks = 0;
        assertFalse(DiLink5MirrorFold.run(car, true));
        assertTrue(car.sends.isEmpty());
        assertTrue(car.pauses.isEmpty());
    }

    @Test
    public void blockedBeforeTheWantedPressSendsOnlyTheRelease() {
        FakeCar car = new FakeCar(2);
        car.blockAfterChecks = 1;
        assertFalse(DiLink5MirrorFold.run(car, true));
        assertEquals(list(0), car.sends);
    }

    @Test
    public void unfoldingIsNeverBlocked() {
        FakeCar car = new FakeCar(1);
        car.blockAfterChecks = 0;
        car.positionAfterPress = 2;
        assertTrue(DiLink5MirrorFold.run(car, false));
        assertEquals(list(0, 2), car.sends);
        assertEquals(list(0), car.releases);
    }

    @Test
    public void aThrowingPressStillReleases() {
        FakeCar car = new FakeCar(2);
        car.throwOnValue = 1;
        assertFalse(DiLink5MirrorFold.run(car, true));
        assertEquals(list(0, 1), car.sends);
        assertEquals(list(0), car.releases);
    }

    @Test
    public void anInterruptDuringThePressStillReleasesAndFails() {
        FakeCar car = new FakeCar(2);
        // Pause 1 is the clearing release; pause 2 is the press hold.
        car.interruptAt = 2;
        assertFalse(DiLink5MirrorFold.run(car, true));
        assertEquals(list(0, 1), car.sends);
        assertEquals(list(0), car.releases);
        assertTrue(Thread.interrupted());
    }

    @Test
    public void aWrongResultCodeFailsAndReleases() {
        FakeCar car = new FakeCar(2);
        car.resultForPress = 5;
        assertFalse(DiLink5MirrorFold.run(car, true));
        assertEquals(list(0, 1), car.sends);
        assertEquals(list(0), car.releases);
    }

    private static List<Integer> list(Integer... values) {
        return new ArrayList<>(java.util.Arrays.asList(values));
    }

    private static List<Long> list(Long... values) {
        return new ArrayList<>(java.util.Arrays.asList(values));
    }

    /** Records every send, release and pause; the position is read after the press. */
    private static final class FakeCar implements DiLink5MirrorFold.Car {
        final List<Integer> sends = new ArrayList<>();
        final List<Integer> releases = new ArrayList<>();
        final List<Long> pauses = new ArrayList<>();
        /** -1: never blocked; N: blocked from the Nth check on (0-based). */
        int blockAfterChecks = -1;
        int checks;
        int polls;
        /** Position 1/2 is returned once this many polls have happened; 0 = at once. */
        int pollsUntilFollowed;
        int throwOnValue = Integer.MIN_VALUE;
        /** Pause number (1-based) that throws, or -1. */
        int interruptAt = -1;
        int resultForPress = 0;
        Object positionAfterPress = 0;
        private final int startPosition;

        FakeCar(int startPosition) {
            this.startPosition = startPosition;
        }

        long polledMs() {
            return (long) polls * DiLink5MirrorFold.POLL_MS;
        }

        @Override
        public boolean blocked() {
            return blockAfterChecks >= 0 && checks++ >= blockAfterChecks;
        }

        @Override
        public Object send(int value) {
            sends.add(value);
            if (value == throwOnValue) throw new IllegalStateException("device gone");
            return value == 0 ? Integer.valueOf(-10) : Integer.valueOf(resultForPress);
        }

        @Override
        public Object release() {
            releases.add(0);
            return Integer.valueOf(-10);
        }

        @Override
        public Object position() {
            polls++;
            return polls >= pollsUntilFollowed ? positionAfterPress : Integer.valueOf(startPosition);
        }

        @Override
        public void pause(long ms) throws InterruptedException {
            pauses.add(ms);
            if (interruptAt >= 0 && pauses.size() == interruptAt) {
                throw new InterruptedException();
            }
        }
    }
}
