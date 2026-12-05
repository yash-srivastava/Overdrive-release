package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.monitor.GearMonitor;

import org.junit.Test;

/**
 * The bar's Screen off: when the panel may go dark, and what brings it back. A touch or a key is BYD's own input policy
 * (the panel reads on again); everything else here is core's watch.
 */
public class BarScreenOffTest {
    private static final long T0 = 1_000_000L;

    private static BarScreenOff.Car car(int gear, boolean acc) {
        BarScreenOff.Car c = new BarScreenOff.Car();
        c.gear = gear;
        c.accOn = acc;
        c.accOnEdgeMs = acc ? 500L : 0L;
        c.accOffEdgeMs = acc ? 0L : 400L;
        c.foreground = "com.example.navigation";
        c.panel = BarScreenOff.PANEL_OFF;
        c.atMs = T0;
        return c;
    }

    private static BarScreenOff.Car later(BarScreenOff.Car c, long ms) {
        BarScreenOff.Car n = new BarScreenOff.Car();
        n.gear = c.gear;
        n.accOn = c.accOn;
        n.accOnEdgeMs = c.accOnEdgeMs;
        n.accOffEdgeMs = c.accOffEdgeMs;
        n.foreground = c.foreground;
        n.call = c.call;
        n.camera = c.camera;
        n.panel = c.panel;
        n.atMs = c.atMs + ms;
        return n;
    }

    private static BarScreenOff.Verdict decide(BarScreenOff.Car atOff, BarScreenOff.Car now) {
        StringBuilder why = new StringBuilder();
        BarScreenOff.Verdict v = BarScreenOff.decide(atOff, atOff.atMs, now, why);
        assertEquals(v == BarScreenOff.Verdict.STAY, why.length() == 0);
        return v;
    }

    @Test
    public void refusedInReverseAndDuringACallLikeBydsOwnBar() {
        assertNotNull(BarScreenOff.refusal(car(GearMonitor.GEAR_R, true)));
        BarScreenOff.Car ringing = car(GearMonitor.GEAR_D, true);
        ringing.call = true;
        assertNotNull(BarScreenOff.refusal(ringing));
        BarScreenOff.Car blindSpot = car(GearMonitor.GEAR_D, true);
        blindSpot.camera = true;
        assertNotNull(BarScreenOff.refusal(blindSpot));
        assertNull(BarScreenOff.refusal(car(GearMonitor.GEAR_D, true)));
        assertNull(BarScreenOff.refusal(car(GearMonitor.GEAR_P, true)));
        assertNull(BarScreenOff.refusal(car(GearMonitor.GEAR_P, false)));
        // An unknown gear doesn't block it.
        assertNull(BarScreenOff.refusal(car(Integer.MIN_VALUE, true)));
    }

    @Test
    public void staysDarkWhileNothingHappens() {
        BarScreenOff.Car off = car(GearMonitor.GEAR_D, true);
        assertEquals(BarScreenOff.Verdict.STAY, decide(off, later(off, 1_000L)));
        assertEquals(BarScreenOff.Verdict.STAY, decide(off, later(off, BarScreenOff.TIMEOUT_MS - 1L)));
        // No read-back on this firmware: the watch keeps going, the touch still wakes it.
        BarScreenOff.Car unknown = later(off, 5_000L);
        unknown.panel = BarScreenOff.PANEL_UNKNOWN;
        assertEquals(BarScreenOff.Verdict.STAY, decide(off, unknown));
    }

    @Test
    public void aTouchOrAKeyHandsItBack() {
        BarScreenOff.Car off = car(GearMonitor.GEAR_D, true);
        BarScreenOff.Car on = later(off, 3_000L);
        on.panel = BarScreenOff.PANEL_ON;
        assertEquals(BarScreenOff.Verdict.RELEASE, decide(off, on));
    }

    @Test
    public void everyGearChangeBringsItBack() {
        for (int to : new int[]{GearMonitor.GEAR_R, GearMonitor.GEAR_P, GearMonitor.GEAR_N}) {
            BarScreenOff.Car off = car(GearMonitor.GEAR_D, true);
            BarScreenOff.Car now = later(off, 2_000L);
            now.gear = to;
            assertEquals(BarScreenOff.Verdict.RESTORE, decide(off, now));
        }
        // A gear that can't be read is not a change.
        BarScreenOff.Car off = car(GearMonitor.GEAR_D, true);
        BarScreenOff.Car lost = later(off, 2_000L);
        lost.gear = Integer.MIN_VALUE;
        assertEquals(BarScreenOff.Verdict.STAY, decide(off, lost));
    }

    @Test
    public void aCallACameraAnotherAppAndTheTimeoutBringItBack() {
        BarScreenOff.Car off = car(GearMonitor.GEAR_D, true);
        BarScreenOff.Car ringing = later(off, 2_000L);
        ringing.call = true;
        assertEquals(BarScreenOff.Verdict.RESTORE, decide(off, ringing));

        BarScreenOff.Car camera = later(off, 2_000L);
        camera.foreground = "com.byd.avc";
        assertEquals(BarScreenOff.Verdict.RESTORE, decide(off, camera));
        // OverDrive's blind-spot card as the driver indicates (a window over the same app, not a new one in front).
        BarScreenOff.Car indicating = later(off, 2_000L);
        indicating.camera = true;
        assertEquals(BarScreenOff.Verdict.RESTORE, decide(off, indicating));
        BarScreenOff.Car unread = later(off, 2_000L);
        unread.foreground = null;
        assertEquals(BarScreenOff.Verdict.STAY, decide(off, unread));

        assertEquals(BarScreenOff.Verdict.RESTORE, decide(off, later(off, BarScreenOff.TIMEOUT_MS)));
    }

    @Test
    public void accOnBringsItBackAndAccOffLetsTheParkingLogicHaveIt() {
        BarScreenOff.Car parked = car(GearMonitor.GEAR_P, false);
        BarScreenOff.Car started = later(parked, 60_000L);
        started.accOn = true;
        started.accOnEdgeMs = parked.atMs + 59_000L;
        assertEquals(BarScreenOff.Verdict.RESTORE, decide(parked, started));

        BarScreenOff.Car driving = car(GearMonitor.GEAR_P, true);
        BarScreenOff.Car stopped = later(driving, 60_000L);
        stopped.accOn = false;
        stopped.accOffEdgeMs = driving.atMs + 59_000L;
        assertEquals(BarScreenOff.Verdict.RELEASE, decide(driving, stopped));

        // Off and on again between two looks is an ACC on.
        BarScreenOff.Car again = later(driving, 2_000L);
        again.accOffEdgeMs = driving.atMs + 500L;
        again.accOnEdgeMs = driving.atMs + 1_500L;
        assertEquals(BarScreenOff.Verdict.RESTORE, decide(driving, again));
    }

    @Test
    public void withAccOffNothingButATouchAKeyOrAccOnLightsTheParkedCar() {
        BarScreenOff.Car parked = car(GearMonitor.GEAR_P, false);
        BarScreenOff.Car now = later(parked, BarScreenOff.TIMEOUT_MS * 2);
        now.foreground = "com.overdrive.app";
        now.call = true;
        assertEquals(BarScreenOff.Verdict.STAY, decide(parked, now));
        now.panel = BarScreenOff.PANEL_ON;
        assertEquals(BarScreenOff.Verdict.RELEASE, decide(parked, now));
    }

    @Test
    public void theReasonIsSaid() {
        BarScreenOff.Car off = car(GearMonitor.GEAR_D, true);
        BarScreenOff.Car now = later(off, 1_000L);
        now.gear = GearMonitor.GEAR_R;
        StringBuilder why = new StringBuilder();
        BarScreenOff.decide(off, off.atMs, now, why);
        assertTrue(why.toString(), why.toString().contains("D to R"));
    }
}
