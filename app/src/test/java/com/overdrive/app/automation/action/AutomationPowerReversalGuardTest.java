package com.overdrive.app.automation.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Before;
import org.junit.Test;

/** Two rules must not switch the car on and off in turn (a Near rule powering on, an Away rule powering off). */
public class AutomationPowerReversalGuardTest {
    private static final String ON = AutomationPowerReversalGuard.POWER_ON;
    private static final String OFF = AutomationPowerReversalGuard.POWER_OFF;
    private static final long WINDOW = AutomationPowerReversalGuard.WINDOW_MS;

    @Before public void clear() {
        AutomationPowerReversalGuard.clear();
    }

    @Test public void anotherRunCannotSwitchTheCarBackOnWithinTheWindow() {
        AutomationPowerReversalGuard.ran(OFF, 1L, true, 10_000);
        assertEquals(4_000, AutomationPowerReversalGuard.heldForMs(ON, 2L, 14_000));
        assertEquals(WINDOW - 1, AutomationPowerReversalGuard.heldForMs(ON, 2L, 10_000 + WINDOW - 1));
        assertEquals(-1, AutomationPowerReversalGuard.heldForMs(ON, 2L, 10_000 + WINDOW));
    }

    @Test public void theSameRunMaySwitchBackOn() {
        AutomationPowerReversalGuard.ran(OFF, 1L, true, 0);
        assertEquals(-1, AutomationPowerReversalGuard.heldForMs(ON, 1L, 1_000));
    }

    @Test public void runsStartedByHandAreNeverHeldOrCounted() {
        AutomationPowerReversalGuard.ran(OFF, null, true, 0);
        assertEquals(-1, AutomationPowerReversalGuard.heldForMs(ON, 7L, 1_000));
        AutomationPowerReversalGuard.ran(OFF, 5L, true, 0);
        assertEquals(-1, AutomationPowerReversalGuard.heldForMs(ON, null, 1_000));
    }

    @Test public void failedSwitchOffIsNotCounted() {
        AutomationPowerReversalGuard.ran(OFF, 1L, false, 0);
        assertEquals(-1, AutomationPowerReversalGuard.heldForMs(ON, 2L, 1_000));
    }

    @Test public void switchingOffIsNeverHeld() {
        AutomationPowerReversalGuard.ran(OFF, 1L, true, 0);
        assertEquals(-1, AutomationPowerReversalGuard.heldForMs(OFF, 2L, 1_000));
        AutomationPowerReversalGuard.ran(ON, 3L, true, 2_000);
        assertEquals(-1, AutomationPowerReversalGuard.heldForMs(OFF, 4L, 3_000));
    }

    @Test public void onlyThePowerRoutesCount() {
        AutomationPowerReversalGuard.ran(OFF + "?x=1", 1L, true, 0);
        assertEquals(1_000, AutomationPowerReversalGuard.heldForMs(ON + "?y=2", 2L, 1_000));
        assertEquals(-1, AutomationPowerReversalGuard.heldForMs(ON + "-later", 2L, 1_000));
        assertEquals(-1, AutomationPowerReversalGuard.heldForMs("/api/vehicle/lock", 2L, 1_000));
        assertEquals(-1, AutomationPowerReversalGuard.heldForMs(null, 2L, 1_000));
        AutomationPowerReversalGuard.clear();
        AutomationPowerReversalGuard.ran("/api/vehicle/power-offline", 1L, true, 0);
        assertEquals(-1, AutomationPowerReversalGuard.heldForMs(ON, 2L, 1_000));
    }

    @Test public void aClockBeforeTheSwitchOffNeverHolds() {
        AutomationPowerReversalGuard.ran(OFF, 1L, true, 10_000);
        assertEquals(-1, AutomationPowerReversalGuard.heldForMs(ON, 2L, 9_000));
    }

    @Test public void apiActionChecksTheGuardBeforeTheRequestAndRecordsAfterIt() throws Exception {
        String source = new String(Files.readAllBytes(Path.of(
                "src/main/java/com/overdrive/app/automation/action/ApiAction.java")), StandardCharsets.UTF_8);
        int trigger = source.indexOf("public boolean triggerWithResult(");
        int held = source.indexOf("AutomationPowerReversalGuard.heldForMs(", trigger);
        int request = source.indexOf("server.automationApiRequest(", trigger);
        int ran = source.indexOf("AutomationPowerReversalGuard.ran(", trigger);
        assertTrue(trigger > 0 && held > trigger && request > held && ran > request);
        assertTrue(source.indexOf("Automations.currentExecutionToken()", trigger) > trigger);
    }
}
