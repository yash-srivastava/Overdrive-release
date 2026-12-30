package com.overdrive.app.byd;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;

import org.junit.Test;

/** #2806: a jump of the cabin's PM2.5 is logged with what the car's climate and OverDrive did. */
public class BydDataCollectorPm25JumpTest {
    public static class Sensor {
        public int getPM2p5OnlineState() { return 1; }
        public int getPM2p5DualChannelDetectState() { return 1; }
        public int getPM2p5AnionState() { return 2; }
    }

    public static class Climate {
        public int getAutoCleanAirState() { return 1; }
        public int getQuickCleanAirState() { return 1; }
        public int getQuickCleanTip() { return 2; }
        public int getAcCompressorMode() { return 0; }
        public int getAcDefrostState(int area) { return 0; }
        public int setAcWindLevel(int source, int level) { return 0; }
    }

    @Test
    public void theLineSaysWhatTheCarAndOverDriveDid() throws Exception {
        Constructor<BydDataCollector> constructor = BydDataCollector.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        BydDataCollector collector = constructor.newInstance();
        Climate climate = new Climate();
        set(collector, "pm25Device", new Sensor());
        set(collector, "acDevice", climate);

        assertNull(collector.pm25Jump(6, 10, 1_000L));
        BydDeviceHelper.callMethod(climate, "setAcWindLevel", 0, 3);
        BydDeviceHelper.callGetter(climate, "getAcDefrostState", 1);
        String jump = collector.pm25Jump(412, 10, 16_000L);
        assertTrue(jump, jump.startsWith("PM2.5 jumped: inside 6 -> 412 in 15 s, outside 10; climate: "));
        assertTrue(jump, jump.contains("; auto purify 1, purifying 1 because 2, compressor 0, manual ?, sensor 1/1/2, engine null rpm; sent to the car: setAcWindLevel(0 3) "));
        assertNull(collector.pm25Jump(400, 10, 31_000L));
    }

    private static void set(BydDataCollector collector, String field, Object value) throws Exception {
        Field f = BydDataCollector.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(collector, value);
    }
}
