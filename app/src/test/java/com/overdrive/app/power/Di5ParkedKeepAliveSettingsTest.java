package com.overdrive.app.power;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class Di5ParkedKeepAliveSettingsTest {

    @Test
    public void defaultsAreInertAndMatchSeededConfig() {
        Di5ParkedKeepAliveSettings s =
                Di5ParkedKeepAliveSettings.fromSurveillance(new JSONObject(), false);
        assertFalse(s.isEnabled());
        assertFalse(s.hasAnyEffectiveLever());
        assertFalse(s.isParkedLinkEffective());
        assertFalse(s.isMcuHoldEffective());
        assertFalse(s.isMcuPowerHoldEffective());
        assertFalse(s.isCameraHeartbeatEffective());
        assertFalse(s.isApHoldEffective());
        // Lever defaults exist but are only effective under the master switch.
        assertTrue(s.parkedLinkInConfig);
        assertTrue(s.mcuHoldInConfig);
        assertTrue(s.mcuPowerHoldInConfig);
        assertFalse(s.cameraHeartbeatInConfig);
        assertFalse(s.apHoldInConfig);
        assertEquals(30, s.reassertSeconds);
        assertEquals(11.8, s.cutoffVoltage, 1e-9);
        assertEquals(3, s.cutoffSamples);
        assertEquals(120, s.voltageMaxAgeSeconds);
    }

    @Test
    public void nullSectionIsTreatedAsDefaults() {
        Di5ParkedKeepAliveSettings s =
                Di5ParkedKeepAliveSettings.fromSurveillance(null, false);
        assertFalse(s.isEnabled());
        assertEquals(Di5ParkedKeepAliveSettings.disabled().toString(), s.toString());
    }

    @Test
    public void masterSwitchEnablesQnxAndMcuHoldsByDefault() throws Exception {
        JSONObject surv = new JSONObject().put(Di5ParkedKeepAliveSettings.KEY_ENABLED, true);
        Di5ParkedKeepAliveSettings s = Di5ParkedKeepAliveSettings.fromSurveillance(surv, false);
        assertTrue(s.isEnabled());
        assertTrue(s.isParkedLinkEffective());
        assertTrue(s.isMcuHoldEffective());
        // OEM-parity power hold rides the MCU hold by default.
        assertTrue(s.isMcuPowerHoldEffective());
        assertFalse(s.isCameraHeartbeatEffective());
        assertFalse(s.isApHoldEffective());
        assertTrue(s.hasAnyEffectiveLever());
    }

    @Test
    public void mcuPowerHoldRidesTheMcuHoldLever() throws Exception {
        // Escape hatch: master ON, power hold explicitly OFF.
        JSONObject hatchOff = new JSONObject()
                .put(Di5ParkedKeepAliveSettings.KEY_ENABLED, true)
                .put(Di5ParkedKeepAliveSettings.KEY_MCU_POWER_HOLD, false);
        Di5ParkedKeepAliveSettings s1 =
                Di5ParkedKeepAliveSettings.fromSurveillance(hatchOff, false);
        assertTrue(s1.isMcuHoldEffective());
        assertFalse(s1.isMcuPowerHoldEffective());
        // MCU hold lever off pulls the power hold with it, even when its own
        // key is true — the power hold is part of the MCU hold, not a fourth lever.
        JSONObject mcuOff = new JSONObject()
                .put(Di5ParkedKeepAliveSettings.KEY_ENABLED, true)
                .put(Di5ParkedKeepAliveSettings.KEY_MCU_HOLD, false)
                .put(Di5ParkedKeepAliveSettings.KEY_MCU_POWER_HOLD, true);
        Di5ParkedKeepAliveSettings s2 =
                Di5ParkedKeepAliveSettings.fromSurveillance(mcuOff, false);
        assertFalse(s2.isMcuHoldEffective());
        assertFalse(s2.isMcuPowerHoldEffective());
        // Kill switch beats everything.
        Di5ParkedKeepAliveSettings s3 = Di5ParkedKeepAliveSettings.fromSurveillance(
                new JSONObject().put(Di5ParkedKeepAliveSettings.KEY_ENABLED, true), true);
        assertFalse(s3.isParkedLinkEffective());
        assertFalse(s3.isMcuPowerHoldEffective());
    }

    @Test
    public void killSwitchForcesEverythingOff() throws Exception {
        JSONObject surv = new JSONObject()
                .put(Di5ParkedKeepAliveSettings.KEY_ENABLED, true)
                .put(Di5ParkedKeepAliveSettings.KEY_CAMERA_HEARTBEAT, true)
                .put(Di5ParkedKeepAliveSettings.KEY_AP_HOLD, true)
                .put(Di5ParkedKeepAliveSettings.KEY_AP_HOLD_PREFLIGHT_PASSED, true);
        Di5ParkedKeepAliveSettings s = Di5ParkedKeepAliveSettings.fromSurveillance(surv, true);
        assertTrue(s.enabledInConfig);
        assertFalse(s.isEnabled());
        assertFalse(s.hasAnyEffectiveLever());
        assertTrue(s.killSwitchActive);
    }

    @Test
    public void killSwitchValueParsing() {
        assertTrue(Di5ParkedKeepAliveSettings.isKillSwitchValue("0"));
        assertTrue(Di5ParkedKeepAliveSettings.isKillSwitchValue(" false "));
        assertTrue(Di5ParkedKeepAliveSettings.isKillSwitchValue("OFF"));
        assertFalse(Di5ParkedKeepAliveSettings.isKillSwitchValue(""));
        assertFalse(Di5ParkedKeepAliveSettings.isKillSwitchValue(null));
        assertFalse(Di5ParkedKeepAliveSettings.isKillSwitchValue("1"));
    }

    @Test
    public void apHoldRequiresRecordedPreflight() throws Exception {
        JSONObject surv = new JSONObject()
                .put(Di5ParkedKeepAliveSettings.KEY_ENABLED, true)
                .put(Di5ParkedKeepAliveSettings.KEY_AP_HOLD, true);
        Di5ParkedKeepAliveSettings noPreflight =
                Di5ParkedKeepAliveSettings.fromSurveillance(surv, false);
        assertFalse(noPreflight.isApHoldEffective());

        surv.put(Di5ParkedKeepAliveSettings.KEY_AP_HOLD_PREFLIGHT_PASSED, true);
        Di5ParkedKeepAliveSettings withPreflight =
                Di5ParkedKeepAliveSettings.fromSurveillance(surv, false);
        assertTrue(withPreflight.isApHoldEffective());
    }

    @Test
    public void numericKeysAreClampedAndMalformedValuesFallBack() throws Exception {
        JSONObject surv = new JSONObject()
                .put(Di5ParkedKeepAliveSettings.KEY_REASSERT_SECONDS, 1)
                .put(Di5ParkedKeepAliveSettings.KEY_CUTOFF_VOLTAGE, 99.0)
                .put(Di5ParkedKeepAliveSettings.KEY_CUTOFF_SAMPLES, 0)
                .put(Di5ParkedKeepAliveSettings.KEY_VOLTAGE_MAX_AGE_SECONDS, "not-a-number");
        Di5ParkedKeepAliveSettings s = Di5ParkedKeepAliveSettings.fromSurveillance(surv, false);
        assertEquals(Di5ParkedKeepAliveSettings.MIN_REASSERT_SECONDS, s.reassertSeconds);
        assertEquals(Di5ParkedKeepAliveSettings.MAX_CUTOFF_VOLTAGE, s.cutoffVoltage, 1e-9);
        assertEquals(Di5ParkedKeepAliveSettings.MIN_CUTOFF_SAMPLES, s.cutoffSamples);
        assertEquals(Di5ParkedKeepAliveSettings.DEFAULT_VOLTAGE_MAX_AGE_SECONDS,
                s.voltageMaxAgeSeconds);
    }

    @Test
    public void oldTransportOptOutSurvivesParsingAndDefaultSeeding() throws Exception {
        JSONObject surveillance = new JSONObject()
                .put(Di5ParkedKeepAliveSettings.KEY_ENABLED, true)
                .put(ParkedLinkContract.LEGACY_CONFIG_KEY, false);
        assertFalse(Di5ParkedKeepAliveSettings.fromSurveillance(surveillance, false)
                .isParkedLinkEffective());
        Di5ParkedKeepAliveSettings.ensureLinkConfig(surveillance);
        assertFalse(surveillance.getBoolean(Di5ParkedKeepAliveSettings.KEY_PARKED_LINK));
        assertFalse(Di5ParkedKeepAliveSettings.fromSurveillance(surveillance, false)
                .isParkedLinkEffective());
    }

    @Test
    public void explicitNewPreferenceWinsOverLegacyValue() throws Exception {
        JSONObject surveillance = new JSONObject()
                .put(Di5ParkedKeepAliveSettings.KEY_ENABLED, true)
                .put(ParkedLinkContract.LEGACY_CONFIG_KEY, false)
                .put(Di5ParkedKeepAliveSettings.KEY_PARKED_LINK, true);
        Di5ParkedKeepAliveSettings.ensureLinkConfig(surveillance);
        assertTrue(Di5ParkedKeepAliveSettings.fromSurveillance(surveillance, false)
                .isParkedLinkEffective());
        surveillance.put(Di5ParkedKeepAliveSettings.KEY_PARKED_LINK, false);
        Di5ParkedKeepAliveSettings.ensureLinkConfig(surveillance);
        assertFalse(Di5ParkedKeepAliveSettings.fromSurveillance(surveillance, false)
                .isParkedLinkEffective());
    }

    @Test
    public void diagnosticCompatibilityAliasHasTheSameEffectiveValue() throws Exception {
        JSONObject surveillance = new JSONObject()
                .put(Di5ParkedKeepAliveSettings.KEY_ENABLED, true);
        for (boolean killSwitch : new boolean[]{false, true}) {
            JSONObject status = Di5ParkedKeepAliveSettings
                    .fromSurveillance(surveillance, killSwitch).toJson();
            assertEquals(status.getBoolean("parkedLink"),
                    status.getBoolean(ParkedLinkContract.LEGACY_SETTINGS_STATUS_KEY));
        }
    }

    @Test
    public void toJsonReportsEffectiveValues() throws Exception {
        JSONObject surv = new JSONObject()
                .put(Di5ParkedKeepAliveSettings.KEY_ENABLED, true)
                .put(Di5ParkedKeepAliveSettings.KEY_MCU_HOLD, false);
        JSONObject j = Di5ParkedKeepAliveSettings.fromSurveillance(surv, false).toJson();
        assertTrue(j.getBoolean("enabled"));
        assertTrue(j.getBoolean("parkedLink"));
        assertFalse(j.getBoolean("mcuHold"));
        assertFalse(j.getBoolean("cameraHeartbeat"));
        assertFalse(j.getBoolean("apHold"));
        assertEquals(30, j.getInt("reassertSeconds"));
    }
    @Test
    public void safeZoneSkipDefaultsOffAndRequiresSelection() throws Exception {
        Di5ParkedKeepAliveSettings defaults =
                Di5ParkedKeepAliveSettings.fromSurveillance(new JSONObject(), false);
        assertFalse(defaults.skipSafeZonesInConfig);
        assertTrue(defaults.safeZoneIds.isEmpty());
        assertFalse(defaults.isSkipSafeZonesEffective());

        JSONObject surv = new JSONObject()
                .put(Di5ParkedKeepAliveSettings.KEY_ENABLED, true)
                .put(Di5ParkedKeepAliveSettings.SETTING_SKIP_SAFE_ZONES, true);
        assertFalse("no selected zones => nothing to skip",
                Di5ParkedKeepAliveSettings.fromSurveillance(surv, false)
                        .isSkipSafeZonesEffective());

        surv.put(Di5ParkedKeepAliveSettings.SETTING_SAFE_ZONE_IDS,
                new JSONArray().put("home").put("work"));
        Di5ParkedKeepAliveSettings selected =
                Di5ParkedKeepAliveSettings.fromSurveillance(surv, false);
        assertTrue(selected.isSkipSafeZonesEffective());
        assertEquals(2, selected.safeZoneIds.size());
        assertEquals("home", selected.safeZoneIds.get(0));
        assertEquals("work", selected.safeZoneIds.get(1));

        // Master off and kill switch both beat the option.
        surv.put(Di5ParkedKeepAliveSettings.KEY_ENABLED, false);
        assertFalse(Di5ParkedKeepAliveSettings.fromSurveillance(surv, false)
                .isSkipSafeZonesEffective());
        surv.put(Di5ParkedKeepAliveSettings.KEY_ENABLED, true);
        assertFalse(Di5ParkedKeepAliveSettings.fromSurveillance(surv, true)
                .isSkipSafeZonesEffective());
    }

    @Test
    public void safeZoneIdParsingSanitizesAndToJsonReportsSelection() throws Exception {
        JSONArray ids = new JSONArray();
        ids.put("home");
        ids.put("bad id");
        ids.put("home");       // duplicate
        ids.put(7);            // non-string
        ids.put("work");
        for (int i = 0; i < 12; i++) ids.put("zone_" + i);
        JSONObject surv = new JSONObject()
                .put(Di5ParkedKeepAliveSettings.KEY_ENABLED, true)
                .put(Di5ParkedKeepAliveSettings.SETTING_SKIP_SAFE_ZONES, true)
                .put(Di5ParkedKeepAliveSettings.SETTING_SAFE_ZONE_IDS, ids);
        Di5ParkedKeepAliveSettings s =
                Di5ParkedKeepAliveSettings.fromSurveillance(surv, false);
        assertEquals(Di5ParkedKeepAliveSettings.MAX_SAFE_ZONES, s.safeZoneIds.size());
        assertEquals("home", s.safeZoneIds.get(0));
        assertEquals("work", s.safeZoneIds.get(1));
        for (String id : s.safeZoneIds) {
            assertTrue(id.matches("[A-Za-z0-9_-]{1,120}"));
        }
        JSONObject json = s.toJson();
        assertTrue(json.getBoolean("skipSafeZones"));
        assertTrue(json.getBoolean("skipSafeZonesInConfig"));
        assertEquals(s.safeZoneIds.size(), json.getJSONArray("safeZoneIds").length());

        // A malformed key (not an array) falls back to an empty selection.
        surv.put(Di5ParkedKeepAliveSettings.SETTING_SAFE_ZONE_IDS, "not-an-array");
        Di5ParkedKeepAliveSettings malformed =
                Di5ParkedKeepAliveSettings.fromSurveillance(surv, false);
        assertTrue(malformed.safeZoneIds.isEmpty());
        assertFalse(malformed.isSkipSafeZonesEffective());
        assertFalse(malformed.toJson().getBoolean("skipSafeZones"));
    }

    @Test
    public void validatedSafeZoneIdsRejectsInvalidSelections() throws Exception {
        JSONArray ok = Di5ParkedKeepAliveSettings.validatedSafeZoneIds(
                new JSONArray().put("home").put("work-1"));
        assertEquals(2, ok.length());
        assertEquals("home", ok.getString(0));

        assertRejected(new JSONArray().put("bad id"));
        assertRejected(new JSONArray().put("home").put("home"));
        assertRejected(new JSONArray().put(5));
        JSONArray tooMany = new JSONArray();
        for (int i = 0; i < 11; i++) tooMany.put("z" + i);
        assertRejected(tooMany);
        assertRejected(null);
    }

    private static void assertRejected(JSONArray raw) {
        try {
            Di5ParkedKeepAliveSettings.validatedSafeZoneIds(raw);
            fail("expected rejection");
        } catch (IllegalArgumentException expected) {
        }
    }
}
