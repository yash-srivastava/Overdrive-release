package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

public class TrafficMonitorPolicyTest {

    @Test
    public void parseBlacklistedAppUidsExtractsApplicationUidsOnly() {
        String output = "Restrict background blacklisted UIDs: 0 1000 9999 10039 10049 10054 10049 1010054\n";
        assertEquals(
                Arrays.asList(10039, 10049, 10054, 1010054),
                TrafficMonitorPolicy.parseBlacklistedAppUids(output)
        );
    }

    @Test
    public void parseBlacklistedAppUidsHandlesEmptyNoneAndErrors() {
        assertEquals(Collections.emptyList(), TrafficMonitorPolicy.parseBlacklistedAppUids(null));
        assertEquals(Collections.emptyList(), TrafficMonitorPolicy.parseBlacklistedAppUids(""));
        assertEquals(
                Collections.emptyList(),
                TrafficMonitorPolicy.parseBlacklistedAppUids("Restrict background blacklisted UIDs: none\n")
        );
        assertEquals(
                Collections.emptyList(),
                TrafficMonitorPolicy.parseBlacklistedAppUids("Error: cmd netpolicy unavailable 99999999999999999999")
        );
    }

    @Test
    public void disableCommandClearsMeteredBlacklistAndPreservesProbeContract() {
        String disableCmd = TrafficMonitorPolicy.applyThenProbeCommand(true);
        assertTrue(disableCmd.contains("pm disable-user"));
        assertTrue(disableCmd.contains("cmd netpolicy list restrict-background-blacklist"));
        assertTrue(disableCmd.contains("cmd netpolicy add restrict-background-whitelist"));
        assertTrue(disableCmd.contains("cmd netpolicy remove restrict-background-whitelist"));
        assertTrue(disableCmd.indexOf("cmd netpolicy") < disableCmd.indexOf("__OD_PROBE__"));

        String enableCmd = TrafficMonitorPolicy.applyCommand(false);
        assertTrue(enableCmd.contains("pm enable"));
        assertFalse(enableCmd.contains("netpolicy"));
    }

    @Test
    public void stateAfterApplyIgnoresEverythingBeforeProbeDelimiter() {
        String output = "Package com.byd.trafficmonitor new state: disabled-user\n"
                + "__OD_PROBE__\n"
                + "package:com.byd.trafficmonitor\n";
        assertEquals(TrafficMonitorPolicy.STATE_DISABLED, TrafficMonitorPolicy.stateAfterApply(output));

        String stillEnabled = "Package com.byd.trafficmonitor new state: enabled\n"
                + "__OD_PROBE__\n"
                + "NOT_DISABLED\n";
        assertEquals(TrafficMonitorPolicy.STATE_ENABLED, TrafficMonitorPolicy.stateAfterApply(stillEnabled));
        assertFalse(TrafficMonitorPolicy.isChangeBlocked(stillEnabled));
    }

    @Test
    public void shellRefusalIsReportedAsBlockedWithStateKeptFromProbe() {
        String output = "Exception occurred while executing 'disable-user':\n"
                + "java.lang.SecurityException: Shell cannot change component state for null to 3\n"
                + "\tat com.android.server.pm.PackageManagerService.setEnabledSettings(PackageManagerService.java:3972)\n"
                + "__OD_PROBE__\n"
                + "NOT_DISABLED\n";
        assertTrue(TrafficMonitorPolicy.isChangeBlocked(output));
        assertEquals(TrafficMonitorPolicy.STATE_ENABLED, TrafficMonitorPolicy.stateAfterApply(output));
    }

    @Test
    public void changeBlockedOnlyInspectsMutationOutput() {
        String output = "Package com.byd.trafficmonitor new state: disabled-user\n"
                + "__OD_PROBE__\n"
                + "Shell cannot change component state\n";
        assertFalse(TrafficMonitorPolicy.isChangeBlocked(output));
        assertFalse(TrafficMonitorPolicy.isChangeBlocked(null));
    }
}
