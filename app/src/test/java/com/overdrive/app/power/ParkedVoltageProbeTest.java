package com.overdrive.app.power;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

public class ParkedVoltageProbeTest {

    private static final long MIN = 60_000L;

    private static ParkedVoltageProbe.Source source(String name, Object value) {
        return new ParkedVoltageProbe.Source(name, () -> value);
    }

    @Test
    public void lineListsEverySourceInOrder() {
        List<ParkedVoltageProbe.Source> sources = Arrays.asList(
                source("mcu", 1),
                source("hu", 12340),
                source(ParkedVoltageProbe.CAR_SOURCE, 12.400001));
        ParkedVoltageProbe.Sampler sampler = new ParkedVoltageProbe.Sampler(sources, String::valueOf);

        assertEquals("12V #1 parkedMin=12 mcu=1 hu=12340 car=12.4 carSameMin=0",
                sampler.sample(1_000L + 12 * MIN, 1_000L));
        assertEquals(1, sampler.samples());
    }

    @Test
    public void failingOrMissingReadsDoNotBreakTheLine() {
        List<ParkedVoltageProbe.Source> sources = Arrays.asList(
                new ParkedVoltageProbe.Source("hu", () -> {
                    throw new IllegalStateException("binder died");
                }),
                source("huLow", null),
                source(ParkedVoltageProbe.CAR_SOURCE, 12.5));
        ParkedVoltageProbe.Sampler sampler = new ParkedVoltageProbe.Sampler(sources, String::valueOf);

        assertEquals("12V #1 parkedMin=0 hu=err:IllegalStateException huLow=n/a car=12.5 carSameMin=0",
                sampler.sample(0L, 0L));
    }

    @Test
    public void carSameMinCountsFromTheLastChangeOfTheCarReading() {
        AtomicReference<Object> car = new AtomicReference<>(12.5);
        List<ParkedVoltageProbe.Source> sources = new ArrayList<>();
        sources.add(new ParkedVoltageProbe.Source(ParkedVoltageProbe.CAR_SOURCE, car::get));
        ParkedVoltageProbe.Sampler sampler = new ParkedVoltageProbe.Sampler(sources, String::valueOf);

        assertTrue(sampler.sample(0L, 0L).endsWith("car=12.5 carSameMin=0"));
        assertTrue(sampler.sample(5 * MIN, 0L).endsWith("car=12.5 carSameMin=5"));
        assertTrue(sampler.sample(10 * MIN, 0L).endsWith("car=12.5 carSameMin=10"));
        car.set(12.400001);
        assertTrue(sampler.sample(15 * MIN, 0L).endsWith("car=12.4 carSameMin=0"));
        assertTrue(sampler.sample(20 * MIN, 0L).endsWith("car=12.4 carSameMin=5"));
        // An unreadable car value is a change too: the log must not claim it stayed the same.
        car.set(null);
        assertTrue(sampler.sample(25 * MIN, 0L).endsWith("car=n/a carSameMin=0"));
    }

    @Test
    public void noCarSourceMeansNoCarSameMin() {
        ParkedVoltageProbe.Sampler sampler = new ParkedVoltageProbe.Sampler(
                Arrays.asList(source("mcu", 1)), String::valueOf);
        assertEquals("12V #1 parkedMin=0 mcu=1", sampler.sample(0L, 0L));
    }

    @Test
    public void formatTrimsFloatNoiseAndKeepsIntegers() {
        assertEquals("12.4", ParkedVoltageProbe.format(12.400001, String::valueOf));
        assertEquals("13.9", ParkedVoltageProbe.format(13.900001, String::valueOf));
        assertEquals("14", ParkedVoltageProbe.format(14.0, String::valueOf));
        assertEquals("0", ParkedVoltageProbe.format(0.0, String::valueOf));
        assertEquals("3.25", ParkedVoltageProbe.format(3.25f, String::valueOf));
        assertEquals("-1.5", ParkedVoltageProbe.format(-1.5, String::valueOf));
        assertEquals("NaN", ParkedVoltageProbe.format(Double.NaN, String::valueOf));
        assertEquals("12000", ParkedVoltageProbe.format(12000, String::valueOf));
        assertEquals("255", ParkedVoltageProbe.format(255L, String::valueOf));
        assertEquals("true", ParkedVoltageProbe.format(Boolean.TRUE, String::valueOf));
        assertEquals("n/a", ParkedVoltageProbe.format(null, String::valueOf));
    }

    @Test
    public void otherValuesGoThroughTheFormatter() {
        assertEquals("ev", ParkedVoltageProbe.format(new Object(), v -> "ev"));
    }

    @SuppressWarnings("unused")
    public static class FakeDevice {
        public int getBatteryVoltage() { return 12000; }
        public int getBatteryVoltage(int index) { return 0; }
        public boolean isBatteryLow() { return false; }
        public double getBatteryPowerVoltage() { return 12.5; }
        public int getMcuStatus() { return 1; }
        public void setBatteryVoltage(int v) {}
        public int getVoltageAt(int index) { return 0; }
        public static int getVoltageStatic() { return 0; }
    }

    @Test
    public void voltageGettersListsOnlyNoArgVoltageOrBatteryGetters() {
        assertEquals(Arrays.asList("getBatteryPowerVoltage", "getBatteryVoltage", "isBatteryLow"),
                ParkedVoltageProbe.voltageGetters(FakeDevice.class));
    }
}
