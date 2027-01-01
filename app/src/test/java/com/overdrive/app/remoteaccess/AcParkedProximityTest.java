package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * Proximity unlock during a router-confirmed remote preconditioning session
 * is unlock-only, and only when every condition holds at once: power on, a
 * remote climate session active, AC on, parked, no driver present, doors
 * closed, and no door opened since the session started. Dropping any one of
 * them denies the exception, so an occupied car with the climate on never
 * unlocks on an arrival.
 */
public class AcParkedProximityTest {

    @Test
    public void remoteSessionAcOnAndParkedAllowsUnlockWhilePowerIsOn() {
        assertTrue(AcParkedProximity.allowsUnlock(1, true, true, false, false, true, false));
        assertTrue(AcParkedProximity.allowsUnlock(2, true, true, false, false, true, false));
    }

    @Test
    public void anyMissingConditionDeniesTheException() {
        // Power off, or no remote session (local AC, or an occupant's AC).
        assertFalse(AcParkedProximity.allowsUnlock(0, true, true, false, false, true, false));
        assertFalse(AcParkedProximity.allowsUnlock(1, false, true, false, false, true, false));
        assertFalse(AcParkedProximity.allowsUnlock(-1, true, true, false, false, true, false));
        // AC off.
        assertFalse(AcParkedProximity.allowsUnlock(1, true, false, false, false, true, false));
        // Moving (or unknown gear/speed, which counts as blocked).
        assertFalse(AcParkedProximity.allowsUnlock(1, true, true, true, false, true, false));
        // Driver present (positive belt/reminder evidence).
        assertFalse(AcParkedProximity.allowsUnlock(1, true, true, false, true, true, false));
        // A door open right now.
        assertFalse(AcParkedProximity.allowsUnlock(1, true, true, false, false, false, false));
        // A door opened since the remote session started, even if closed now.
        assertFalse(AcParkedProximity.allowsUnlock(1, true, true, false, false, true, true));
    }

    @Test
    public void gatesApplyTheExceptionUnlockOnly() throws Exception {
        String handler = read("app/src/main/java/com/overdrive/app/server/RemoteAccessApiHandler.java");
        assertTrue(handler.contains("AcParkedProximity.allowsUnlock(power)"));
        assertTrue(handler.contains("\"unlock\".equals(action) && AcParkedProximity.allowsUnlock(power)"));
        int initialCheck = handler.indexOf("!decision.vehicleEligible(live, power)");
        assertTrue(initialCheck >= 0);
        assertTrue(handler.indexOf("!decision.vehicleEligible(live, recheckedPower)", initialCheck + 1) > initialCheck);
        assertTrue(handler.contains("power != 0 && !AcParkedProximity.allowsUnlock(power)"));
        // The lock dispatch keeps the strict power gate: no lock path may pass
        // through the preconditioning exception.
        assertFalse(handler.contains("\"lock\".equals(action) && AcParkedProximity.allowsUnlock"));

        // The app-process collector reads the daemon's remote session over
        // the loopback channel; it must not use the daemon's direct read.
        String monitor = read("app/src/main/java/com/overdrive/app/remoteaccess/BluetoothAccessMonitor.java");
        assertTrue(monitor.contains("AcParkedProximity.allowsUnlockFromAppProcess(power)"));
        assertTrue(monitor.contains("AcParkedProximity.observePoweredOffFromAppProcess()"));
        assertFalse(monitor.contains("AcParkedProximity.allowsUnlock("));

        String watchdog = read("app/src/main/java/com/overdrive/app/remoteaccess/ProximityCollectorWatchdog.java");
        assertTrue(watchdog.contains("AcParkedProximity.isPreconditioningParked()"));
        assertTrue(watchdog.contains("off ? AcParkedProximity.allowsUnlock(0)"));
        // The old AC-only exception is gone everywhere: no gate may arm on
        // AC-on-parked alone.
        assertFalse(watchdog.contains("AcParkedProximity.isAcOnAndParked()"));
        assertFalse(monitor.contains("AcParkedProximity.isAcOnAndParked()"));
        assertFalse(handler.contains("AcParkedProximity.isAcOnAndParked()"));
    }

    @Test
    public void helperUsesTheRemoteSessionSignal() throws Exception {
        String helper = read("app/src/main/java/com/overdrive/app/remoteaccess/AcParkedProximity.java");
        // Both readers also reach the session check when power is confirmed off.
        String modelGate = "if (Sealion7Preheat.selected()) return false;";
        assertTrue(helper.contains(modelGate + "\n            return evaluate(power, isRemoteClimateActive());"));
        assertTrue(helper.contains(modelGate + "\n            return evaluate(power, isRemoteClimateActiveFromDaemon());"));
        assertTrue(helper.contains("isRemoteClimateActive()"));
        assertTrue(helper.contains("readDriverOccupancyNow()"));
        assertTrue(helper.contains("readAllDoorOpenStates()"));
        assertTrue(helper.contains("allowsUnlockFromAppProcess"));
        assertTrue(helper.contains("if (doorOpenedDuringSession) allowsUnlockFromAppProcess(0);"));
        assertTrue(helper.contains("/api/vehicle/state"));
    }

    @Test
    public void powerOffClearsTheDoorLatchOnlyWhenTheRemoteSessionHasEnded() throws Exception {
        Field doorLatch = AcParkedProximity.class.getDeclaredField("doorOpenedDuringSession");
        doorLatch.setAccessible(true);
        Method evaluate = AcParkedProximity.class.getDeclaredMethod("evaluate", int.class, Boolean.class);
        evaluate.setAccessible(true);

        try {
            doorLatch.setBoolean(null, true);
            assertFalse((Boolean) evaluate.invoke(null, 0, true));
            assertTrue(doorLatch.getBoolean(null));

            assertFalse((Boolean) evaluate.invoke(null, 0, null));
            assertTrue(doorLatch.getBoolean(null));

            assertFalse((Boolean) evaluate.invoke(null, 0, false));
            assertFalse(doorLatch.getBoolean(null));
        } finally {
            doorLatch.setBoolean(null, false);
        }
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get("").toAbsolutePath();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate repository file: " + relativePath);
    }
}
