package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * Proximity unlock while the AC runs on a parked car is unlock-only:
 * power on + AC on + parked allows an unlock, and every other combination
 * (including power on with the AC off, or a moving car) denies it.
 */
public class AcParkedProximityTest {

    @Test
    public void acOnAndParkedAllowsUnlockWhilePowerIsOn() {
        assertTrue(AcParkedProximity.allowsUnlock(1, true, false));
        assertTrue(AcParkedProximity.allowsUnlock(2, true, false));
    }

    @Test
    public void powerOffAcOffOrMovingDeniesTheException() {
        assertFalse(AcParkedProximity.allowsUnlock(0, true, false));
        assertFalse(AcParkedProximity.allowsUnlock(0, false, false));
        assertFalse(AcParkedProximity.allowsUnlock(1, false, false));
        assertFalse(AcParkedProximity.allowsUnlock(1, true, true));
        assertFalse(AcParkedProximity.allowsUnlock(1, false, true));
        assertFalse(AcParkedProximity.allowsUnlock(-1, true, false));
    }

    @Test
    public void gatesApplyTheExceptionUnlockOnly() throws Exception {
        String handler = read("app/src/main/java/com/overdrive/app/server/RemoteAccessApiHandler.java");
        assertTrue(handler.contains("AcParkedProximity.allowsUnlock(power)"));
        assertTrue(handler.contains("\"unlock\".equals(action) && AcParkedProximity.allowsUnlock(power)"));
        assertTrue(handler.contains("\"unlock\".equals(action) && AcParkedProximity.allowsUnlock(recheckedPower)"));
        // The lock dispatch keeps the strict power gate: no lock path may pass
        // through the AC-parked exception.
        assertFalse(handler.contains("\"lock\".equals(action) && AcParkedProximity.allowsUnlock"));

        String monitor = read("app/src/main/java/com/overdrive/app/remoteaccess/BluetoothAccessMonitor.java");
        assertTrue(monitor.contains("AcParkedProximity.allowsUnlock(power)"));

        String watchdog = read("app/src/main/java/com/overdrive/app/remoteaccess/ProximityCollectorWatchdog.java");
        assertTrue(watchdog.contains("AcParkedProximity.isAcOnAndParked()"));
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
