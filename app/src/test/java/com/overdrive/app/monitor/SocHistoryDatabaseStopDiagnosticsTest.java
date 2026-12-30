package com.overdrive.app.monitor;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** #2461: BMS stop-state vocabulary; unknown/no-code stays empty. */
public class SocHistoryDatabaseStopDiagnosticsTest {

    @Test
    public void terminalCodesMapToStopTokens() {
        assertEquals("finished", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_CHARG_FINISH));
        assertEquals("terminated", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_CHARG_TERMINATE));
        assertEquals("scheduled", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_SCHEDULE));
        assertEquals("timeout", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_TIMEOUT));
    }

    @Test
    public void breakdownCodesMapToFault() {
        assertEquals("fault", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_BREAKDOWN_C10));
        assertEquals("fault", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_BREAKDOWN_CHARGING_GUN));
        assertEquals("fault", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_BREAKDOWN_AC));
        assertEquals("fault", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_BREAKDOWN_CHARGER));
    }

    @Test
    public void readyAndDischargeFinishMapToTokens() {
        assertEquals("ready", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_READY));
        assertEquals("discharge-finished", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_DISCHARG_FINISH));
    }

    @Test
    public void onlyEvidenceStopSourcesAreRecordable() {
        String[] sources = {"edge-unplug", "v2l-export", "v2l-export-callback",
                "completed-session-barrier", "l1-bms-negative",
                "bms-terminal-callback"};
        for (String source : sources) {
            org.junit.Assert.assertTrue(source,
                    SocHistoryDatabase.isRecordableStopSource(source));
        }
        // Inferred OFF verdicts and unknown stay unrecorded.
        org.junit.Assert.assertFalse(
                SocHistoryDatabase.isRecordableStopSource("l2-power-negative"));
        org.junit.Assert.assertFalse(
                SocHistoryDatabase.isRecordableStopSource("l3-not-inferred"));
        org.junit.Assert.assertFalse(
                SocHistoryDatabase.isRecordableStopSource("external-telemetry"));
        org.junit.Assert.assertFalse(SocHistoryDatabase.isRecordableStopSource(""));
        org.junit.Assert.assertFalse(SocHistoryDatabase.isRecordableStopSource(null));
    }

    @Test
    public void noCodeAndNonTerminalCodesStayEmpty() {
        assertEquals("", SocHistoryDatabase.bmsStopStateName(null));
        assertEquals("", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_CHARGING));
        assertEquals("", SocHistoryDatabase.bmsStopStateName(
                ChargingStateData.CHARGING_BATTERY_STATE_IDLE));
        assertEquals("", SocHistoryDatabase.bmsStopStateName(99));
    }
}