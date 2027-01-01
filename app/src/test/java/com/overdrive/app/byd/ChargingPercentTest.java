package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;

import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** A Seal's charging percent stayed at the first reading of the charge: 67% while the battery went on to 68%. */
public class ChargingPercentTest {

    public static final class Instrument {
        public int percent = 64;
        public Object get(int[] ids, Class<?> type) {
            return ids[0] == BydFeatureIds.INSTRUMENT_CHARGING_CHARGE_PERCENT_DD ? percent : null;
        }
    }

    public static final class Charging {
        public int percent = 50;
        public int getChargingPercent() { return percent; }
    }

    private final Instrument instrument = new Instrument();
    private BydDataCollector collector;

    @Before
    public void setUp() throws Exception {
        Constructor<BydDataCollector> constructor = BydDataCollector.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        collector = constructor.newInstance();
        set("instrumentDevice", instrument);
    }

    private void set(String name, Object value) throws Exception {
        Field f = BydDataCollector.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(collector, value);
    }

    private BydVehicleData poll(BydVehicleData previous) throws Exception {
        BydVehicleData.Builder b = previous == null ? new BydVehicleData.Builder() : previous.toBuilder();
        for (String step : new String[]{"collectCharging", "collectInstrument"}) {
            Method m = BydDataCollector.class.getDeclaredMethod(step, BydVehicleData.Builder.class);
            m.setAccessible(true);
            m.invoke(collector, b);
        }
        return b.build();
    }

    @Test
    public void theInstrumentPercentIsReadAgainOnEveryPoll() throws Exception {
        BydVehicleData first = poll(null);
        assertEquals(64, first.chargingPercent);
        instrument.percent = 68;
        assertEquals(68, poll(first).chargingPercent);
    }

    @Test
    public void thePercentEndsWithTheCharge() throws Exception {
        instrument.percent = 99;
        BydVehicleData charging = poll(null);
        assertEquals(99, charging.chargingPercent);
        instrument.percent = 255; // what a Seal answers after a full charge, cable still in
        assertEquals(BydVehicleData.UNAVAILABLE, poll(charging).chargingPercent);
    }

    @Test
    public void theChargingDeviceStillComesFirst() throws Exception {
        set("chargingDevice", new Charging());
        assertEquals(50, poll(poll(null)).chargingPercent);
    }

    @Test
    public void aMissingInstrumentCannotKeepTheLastPercentWhenTheChargerStopsReporting() throws Exception {
        set("instrumentDevice", null);
        Charging charger = new Charging();
        set("chargingDevice", charger);
        charger.percent = 99;
        BydVehicleData charging = poll(null);
        assertEquals(99, charging.chargingPercent);
        charger.percent = 255;
        BydVehicleData ended = poll(charging);
        assertEquals(BydVehicleData.UNAVAILABLE, ended.chargingPercent);
        charger.percent = 0;
        assertEquals(0, poll(ended).chargingPercent);
    }

    @Test
    public void anInvalidChargerReadingStillFallsBackToTheInstrument() throws Exception {
        Charging charger = new Charging();
        set("chargingDevice", charger);
        BydVehicleData first = poll(null);
        assertEquals(50, first.chargingPercent);
        charger.percent = 255;
        assertEquals(64, poll(first).chargingPercent);
    }

    @Test
    public void anInstrumentReadingExpiresWhenTheHandleDisappearsAndRecoversOnReturn() throws Exception {
        BydVehicleData first = poll(null);
        assertEquals(64, first.chargingPercent);
        set("instrumentDevice", null);
        BydVehicleData missing = poll(first);
        assertEquals(BydVehicleData.UNAVAILABLE, missing.chargingPercent);
        instrument.percent = 68;
        set("instrumentDevice", instrument);
        assertEquals(68, poll(missing).chargingPercent);
    }
}
