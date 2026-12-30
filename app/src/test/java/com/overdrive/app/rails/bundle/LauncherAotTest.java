package com.overdrive.app.rails.bundle;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

public class LauncherAotTest {
    @Test
    public void noVehicleReadIfNothingCanRun() {
        BooleanSupplier unexpected = () -> { throw new AssertionError("unexpected driving check"); };
        assertEquals(LauncherAot.NONE, LauncherAot.plan(null, true, null, true, unexpected));
        assertEquals(LauncherAot.NONE, LauncherAot.plan("new", false, null, true, unexpected));
        assertEquals(LauncherAot.NONE, LauncherAot.plan("same", true, "same", false, unexpected));
    }

    @Test
    public void drivingDuringProfileBroadcastDefersBothCompileFilters() {
        for (String filter : new String[]{"speed-profile", "speed"}) {
            AtomicBoolean driving = new AtomicBoolean();
            assertEquals(LauncherAot.FULL, LauncherAot.plan("new", true, null, false, driving::get));
            assertNull(LauncherAot.launcherFilter(true, () -> {
                driving.set(true);
                return filter;
            }, driving::get));

            assertEquals(LauncherAot.WAIT, LauncherAot.plan("new", true, null, false, driving::get));
            driving.set(false);
            assertEquals(filter, LauncherAot.launcherFilter(true, () -> filter, driving::get));
        }
    }

    @Test
    public void bootRefreshNeedsNeitherABroadcastNorASecondRead() {
        assertEquals(LauncherAot.REFRESH, LauncherAot.plan("same", true, "same", true, () -> false));
        assertEquals("speed-profile", LauncherAot.launcherFilter(false,
                () -> { throw new AssertionError("unexpected profile broadcast"); },
                () -> { throw new AssertionError("duplicate driving check"); }));
    }

    @Test
    public void coreUsesTheCurrentDrivingStateAfterLauncherWork() {
        AtomicBoolean driving = new AtomicBoolean();
        BooleanSupplier current = driving::get;
        assertEquals(LauncherAot.FULL, LauncherAot.plan("launcher", true, null, false, current));
        driving.set(true);
        assertEquals(LauncherAot.WAIT, LauncherAot.plan("core", true, null, false, current));
        assertEquals(LauncherAot.WAIT, LauncherAot.plan("core", true, "core", true, current));
        driving.set(false);
        assertEquals(LauncherAot.FULL, LauncherAot.plan("core", true, null, false, current));
        assertEquals(LauncherAot.REFRESH, LauncherAot.plan("core", true, "core", true, current));
    }
}
