package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.json.JSONObject;
import org.junit.Test;

public class DoorWindowVentPolicyTest {
    private static final int OPEN = DoorWindowVentPolicy.DOOR_OPEN;
    private static final int CLOSED = DoorWindowVentPolicy.DOOR_CLOSED;

    private final DoorWindowVentPolicy policy = new DoorWindowVentPolicy();
    private final FakeCar car = new FakeCar();

    @Test
    public void lowersAClosedWindowWhenItsDoorOpensAndRaisesItOnceTheDoorIsShut() {
        policy.onDoor(car, 1, CLOSED);
        policy.onDoor(car, 1, OPEN);
        assertEquals(List.of("1@10"), car.lowered);

        car.percent[1] = 10;
        policy.onDoor(car, 1, CLOSED);
        assertEquals(Long.valueOf(1_000), car.delays.get(1));
        car.runPending(1);
        assertEquals(List.of(1), car.raised);

        car.percent[1] = 0;
        car.runPending(1);
        assertTrue(car.notified.isEmpty());
        assertNull(car.pending.get(1));
    }

    @Test
    public void raisesEvenWhenTheDoorShutBeforeTheWindowStartedMoving() {
        policy.onDoor(car, 2, OPEN);
        policy.onDoor(car, 2, CLOSED);
        car.runPending(2);
        assertEquals(List.of(2), car.raised);
    }

    @Test
    public void leavesWindowsThatAreOpenOrUnreadable() {
        car.percent[1] = 30;
        car.percent[2] = -1;
        policy.onDoor(car, 1, OPEN);
        policy.onDoor(car, 2, OPEN);
        assertTrue(car.lowered.isEmpty());
    }

    @Test
    public void onlyActsWhileTheCarIsConfirmedParked() {
        car.movement = "moving";
        policy.onDoor(car, 1, OPEN);
        car.movement = "state_unknown";
        policy.onDoor(car, 2, OPEN);
        assertTrue(car.lowered.isEmpty());
    }

    @Test
    public void isOffByDefaultAndCoversTheFrontDoorsUnlessAllAreChosen() {
        car.settings = DoorWindowVentPolicy.Settings.from(null);
        policy.onDoor(car, 1, OPEN);
        assertTrue(car.lowered.isEmpty());

        car.settings = new DoorWindowVentPolicy.Settings(true, 10, "front", 1_000);
        policy.onDoor(car, 3, OPEN);
        assertTrue(car.lowered.isEmpty());

        car.settings = new DoorWindowVentPolicy.Settings(true, 15, "all", 1_000);
        policy.onDoor(car, 4, OPEN);
        assertEquals(List.of("4@15"), car.lowered);
    }

    @Test
    public void ignoresRepeatedSamplesOfTheSameState() {
        policy.onDoor(car, 1, OPEN);
        policy.onDoor(car, 1, OPEN);
        assertEquals(1, car.lowered.size());
        policy.onDoor(car, 1, CLOSED);
        policy.onDoor(car, 1, CLOSED);
        assertEquals(1, car.scheduled);
    }

    @Test
    public void reopeningBeforeTheRaiseKeepsTheWindowDownWithoutLoweringAgain() {
        policy.onDoor(car, 1, OPEN);
        car.percent[1] = 10;
        policy.onDoor(car, 1, CLOSED);
        policy.onDoor(car, 1, OPEN);
        assertNull(car.pending.get(1));
        assertEquals(1, car.lowered.size());

        policy.onDoor(car, 1, CLOSED);
        car.runPending(1);
        assertEquals(List.of(1), car.raised);
    }

    @Test
    public void leavesAWindowThatWasMovedByHand() {
        policy.onDoor(car, 1, OPEN);
        car.percent[1] = 40;
        policy.onDoor(car, 1, CLOSED);
        car.runPending(1);
        assertTrue(car.raised.isEmpty());
        assertNull(car.pending.get(1));
    }

    @Test
    public void retriesOnceThenWarnsWhenTheWindowStaysOpen() {
        policy.onDoor(car, 1, OPEN);
        car.percent[1] = 10;
        policy.onDoor(car, 1, CLOSED);
        car.runPending(1);
        assertEquals(Long.valueOf(DoorWindowVentPolicy.VERIFY_MS), car.delays.get(1));
        car.runPending(1);
        assertEquals(List.of(1, 1), car.raised);
        car.runPending(1);
        assertEquals(List.of(1), car.notified);
        assertNull(car.pending.get(1));
    }

    @Test
    public void movesTheWindowBesideTheDoorOnARightHandDriveCar() {
        car.rhd = true;
        policy.onDoor(car, 1, OPEN);
        policy.onDoor(car, 2, OPEN);
        assertEquals(List.of("2@10", "1@10"), car.lowered);

        car.percent[2] = 10;
        car.rhd = false;
        policy.onDoor(car, 1, CLOSED);
        car.runPending(1);
        assertEquals(List.of(2), car.raised);
        car.percent[2] = 0;
        car.runPending(1);
        assertTrue(car.notified.isEmpty());

        car.percent[1] = 10;
        car.percent[2] = 40;
        policy.onDoor(car, 2, CLOSED);
        car.runPending(2);
        assertEquals(List.of(2, 1), car.raised);
    }

    @Test
    public void settingsPatchNeedsEveryFieldInRange() throws Exception {
        JSONObject ok = new JSONObject().put("enabled", true).put("percent", 15)
                .put("doors", "all").put("closeDelayMs", 2_000);
        JSONObject patch = DoorWindowVentPolicy.Settings.patchFrom(ok);
        assertNotNull(patch);
        DoorWindowVentPolicy.Settings saved = DoorWindowVentPolicy.Settings.from(patch);
        assertTrue(saved.enabled);
        assertEquals(15, saved.percent);
        assertEquals("all", saved.doors);
        assertEquals(2_000, saved.closeDelayMs);

        assertNull(DoorWindowVentPolicy.Settings.patchFrom(new JSONObject(ok.toString()).put("percent", 5)));
        assertNull(DoorWindowVentPolicy.Settings.patchFrom(new JSONObject(ok.toString()).put("doors", "rear")));
        assertNull(DoorWindowVentPolicy.Settings.patchFrom(new JSONObject(ok.toString()).put("closeDelayMs", 9_000)));
        assertNull(DoorWindowVentPolicy.Settings.patchFrom(new JSONObject(ok.toString()).put("enabled", "yes")));
        assertFalse(DoorWindowVentPolicy.Settings.from(new JSONObject().put("doorVentPercent", 99)).enabled);
        assertEquals(30, DoorWindowVentPolicy.Settings.from(new JSONObject().put("doorVentPercent", 99)).percent);
    }

    /** A car whose windows only move when the test says so; scheduled work runs on demand. */
    private static final class FakeCar implements DoorWindowVentPolicy.Port {
        DoorWindowVentPolicy.Settings settings = new DoorWindowVentPolicy.Settings(true, 10, "front", 1_000);
        String movement;
        boolean rhd;
        /** By physical window area; door N is window N while {@link #rhd} is false. */
        final int[] percent = new int[5];
        final List<String> lowered = new ArrayList<>();
        final List<Integer> raised = new ArrayList<>();
        final List<Integer> notified = new ArrayList<>();
        final Map<Integer, Runnable> pending = new HashMap<>();
        final Map<Integer, Long> delays = new HashMap<>();
        int scheduled;

        void runPending(int area) {
            Runnable task = pending.remove(area);
            assertNotNull("nothing pending for area " + area, task);
            task.run();
        }

        public DoorWindowVentPolicy.Settings settings() { return settings; }
        public String movementBlockReason() { return movement; }
        public boolean rightHandDrive() { return rhd; }
        public int windowPercent(int window) { return percent[window]; }

        public boolean lower(int area, int target) {
            lowered.add(area + "@" + target);
            return true;
        }

        public boolean raise(int area) {
            raised.add(area);
            return true;
        }

        public void schedule(int area, long delayMs, Runnable task) {
            pending.put(area, task);
            delays.put(area, delayMs);
            scheduled++;
        }

        public void cancel(int area) { pending.remove(area); }
        public void notifyLeftOpen(int area) { notified.add(area); }
        public void log(String message) {}
    }
}
