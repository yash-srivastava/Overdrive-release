package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

public class VehicleSettingsTest {

    private static final int[] UNAVAILABLE = {-1, -10011, -10012, 65535, -2147482648, -2147482645};

    private static VehicleSettings.Setting get(String key) {
        for (VehicleSettings.Setting s : VehicleSettings.all()) if (s.key.equals(key)) return s;
        throw new AssertionError("no setting " + key);
    }

    @Test
    public void anUnavailableReadIsNeverPublished() {
        for (VehicleSettings.Setting s : VehicleSettings.all()) {
            for (int raw : UNAVAILABLE) assertNull(s.key + " " + raw, s.decode(raw));
        }
    }

    @Test
    public void aFeatureTheCarDeniesIsLeftOutButAnUnknownAnswerIsNot() {
        VehicleSettings.Setting wiper = get("auto_wiper");
        assertNull(wiper.decodeIfPresent(1, 0, true));
        assertEquals(1, wiper.decodeIfPresent(1, 1, true));
        assertEquals(1, wiper.decodeIfPresent(1, -1, true));
    }

    @Test
    public void aSettingTheCarDoesNotHaveIsNotShownAsOff() {
        assertNull(get("fob_open_windows").decodeIfPresent(0, -1, false));
        assertEquals(0, get("fob_open_windows").decodeIfPresent(0, -1, true));
        for (VehicleSettings.Setting s : VehicleSettings.all()) {
            if (s.decode(0) != null) {
                assertTrue(s.key + " accepts 0 without a fitted check", s.fitted != null || s.shown != null
                        || s.fittedIds.length > 0 || s.adas && s.feature != null);
            }
        }
    }

    @Test
    public void offIsZeroOrTwoDependingOnTheSetting() {
        VehicleSettings.Setting lock = get("lock_while_driving");
        assertEquals(0, lock.decode(0));
        assertEquals(1, lock.decode(1));
        assertNull(lock.decode(2));
        assertEquals(Integer.valueOf(0), lock.encode(0));

        VehicleSettings.Setting wiper = get("auto_wiper");
        assertEquals(0, wiper.decode(2));
        assertEquals(1, wiper.decode(1));
        assertNull(wiper.decode(0));
        assertEquals(Integer.valueOf(2), wiper.encode(0));
    }

    @Test
    public void selectsUseTheWordsOnTheCarsScreen() {
        assertEquals("all doors", get("remote_unlock").decode(0));
        assertEquals("driver door", get("remote_unlock").decode(1));
        assertEquals("off", get("handle_auto_fold").decode(1));
        assertEquals("5 min", get("handle_auto_fold").decode(3));
        assertNull(get("handle_auto_fold").decode(0));
        assertEquals("whole", get("ambient_area").decode(3));
        assertEquals("16 A", get("ac_charge_current").decode(4));
        assertEquals("max", get("ac_charge_current").decode(5));
    }

    @Test
    public void thePortLocksThirdModeIsNotShownAsOnOrOff() {
        assertEquals(1, get("charging_port_lock").decode(1));
        assertNull(get("charging_port_lock").decode(2));
    }

    @Test
    public void theSpeedLimitToneIsReadAndWrittenWithDifferentValues() {
        VehicleSettings.Setting tone = get("speed_limit_tone");
        assertEquals(1, tone.decode(0));
        assertEquals(0, tone.decode(1));
        assertEquals(Integer.valueOf(2), tone.encode(1));
        assertEquals(Integer.valueOf(1), tone.encode(0));
        assertEquals(0, tone.readBack(2));
        assertEquals(1, tone.readBack(1));
        assertEquals(30, get("headlights_after_exit").readBack(30));
    }

    @Test
    public void highBeamIsOnInEveryWorkingState() {
        VehicleSettings.Setting beam = get("high_beam");
        assertEquals(0, beam.decode(0));
        for (int state = 1; state <= 3; state++) assertEquals(1, beam.decode(state));
        assertNull(beam.decode(4));  // fault
        assertNull(beam.decode(5));  // camera blocked
        assertEquals(Integer.valueOf(1), beam.encode(1));
    }

    @Test
    public void everythingOnTheAdasDeviceIsADrivingSetting() {
        for (VehicleSettings.Setting s : VehicleSettings.all()) {
            if (s.adas) assertTrue(s.key, s.driving);
        }
        assertEquals("vibration", get("lane_alert").decode(0));
        assertEquals("sound", get("lane_alert").decode(1));
    }

    @Test
    public void numbersStayInRangeAndOnStep() {
        VehicleSettings.Setting lights = get("headlights_after_exit");
        assertEquals(Integer.valueOf(30), lights.encode(34));
        assertEquals(Integer.valueOf(60), lights.encode(60));
        assertNull(lights.encode(61));
        assertNull(get("tailgate_height").encode(14));
        assertEquals(100, get("tailgate_height").decode(100));
    }

    @Test
    public void everySettingCanBeReadAndWritten() {
        Set<String> keys = new HashSet<>();
        for (BydCarSettings.CarSetting s : BydCarSettings.registry()) keys.add("setting_" + s.key);
        for (VehicleSettings.Setting s : VehicleSettings.all()) {
            assertTrue(s.key + " is already used", keys.add(s.stateKey()));
            assertTrue(s.key, s.getter != null && s.setter != null || s.readId != 0 && s.writeId != 0);
        }
    }
}
