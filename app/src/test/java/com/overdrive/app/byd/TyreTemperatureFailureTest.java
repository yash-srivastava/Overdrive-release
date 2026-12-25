package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** The tyre temperature poll gets over the times the car has no reading. */
public class TyreTemperatureFailureTest {
    private static final int NO_READING = 471;   // a parked car
    private static final int SDK_FAILED = -2147482648;
    private static final int SDK_INVALID = -2147482645;

    @Test
    public void aGetterThatWorkedIsKeptWithoutAReading() throws Exception {
        FakeInstrument instrument = new FakeInstrument();
        BydDataCollector collector = collectorWith(instrument, new FakeTyre());
        instrument.value = 22;
        poll(collector, 1);
        instrument.value = NO_READING;
        poll(collector, 5);
        instrument.value = SDK_FAILED;
        poll(collector, 5);
        assertEquals(22, frontLeft(collector));
        instrument.value = 31;
        poll(collector, 1);
        assertEquals(31, frontLeft(collector));
    }

    @Test
    public void aSearchThatStartedWithoutReadingsWaitsOnTheFirstGetter() throws Exception {
        FakeInstrument instrument = new FakeInstrument();
        BydDataCollector collector = collectorWith(instrument, new FakeTyre());
        poll(collector, 20);
        instrument.value = 25;
        poll(collector, 1);
        assertEquals(25, frontLeft(collector));
    }

    @Test
    public void aFallbackThatWorksIsStillFound() throws Exception {
        FakeTyre tyre = new FakeTyre();
        BydDataCollector collector = collectorWith(new FakeInstrument(), tyre);
        tyre.value = 24;
        poll(collector, 4);
        assertEquals(24, frontLeft(collector));
    }

    public static final class FakeInstrument {
        volatile int value = NO_READING;

        public int getWheelTemperature(int position) {
            return value;
        }
    }

    public static final class FakeTyre {
        volatile int value = SDK_INVALID;

        public int getTyreBatteryValue(int area) {
            return value;
        }
    }

    private static BydDataCollector collectorWith(Object instrument, Object tyre) throws Exception {
        Constructor<BydDataCollector> constructor = BydDataCollector.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        BydDataCollector collector = constructor.newInstance();
        field("instrumentDevice").set(collector, instrument);
        field("tyreDevice").set(collector, tyre);
        return collector;
    }

    private static void poll(BydDataCollector collector, int rounds) throws Exception {
        Method poll = BydDataCollector.class.getDeclaredMethod("pollPerWheelTyreTemp", int.class);
        poll.setAccessible(true);
        for (int round = 0; round < rounds; round++) {
            for (int wheel = 0; wheel < 4; wheel++) poll.invoke(collector, wheel);
        }
    }

    private static int frontLeft(BydDataCollector collector) throws Exception {
        return ((int[]) field("tyreTemperatureCache").get(collector))[0];
    }

    private static Field field(String name) throws Exception {
        Field field = BydDataCollector.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
