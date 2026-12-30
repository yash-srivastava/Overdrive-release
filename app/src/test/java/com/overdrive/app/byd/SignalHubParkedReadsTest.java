package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The DiLink 3/4 read paths the OverDrive Launcher's rails reader and the Custom Layouts fast sampler call, through the
 * real collector with counting devices: how many getter calls a parked car costs, and that the wiring the 2026-12-05
 * car run missed (the summary, the pushes) is in place.
 */
public class SignalHubParkedReadsTest {

    /** Counts its getter calls; the SDK's speed device as the collector reads it. */
    public static final class Speed {
        public final AtomicInteger speedCalls = new AtomicInteger();
        public final AtomicInteger brakeCalls = new AtomicInteger();
        public volatile double speed;
        public volatile int brake;

        public double getCurrentSpeed() {
            speedCalls.incrementAndGet();
            return speed;
        }

        public int getBrakeDeepness() {
            brakeCalls.incrementAndGet();
            return brake;
        }
    }

    /** Counts its getter calls; the SDK's light device, every lamp off. */
    public static final class Light {
        public final AtomicInteger turnCalls = new AtomicInteger();
        public final AtomicInteger stopCalls = new AtomicInteger();
        public final AtomicInteger statusCalls = new AtomicInteger();
        public final AtomicInteger drlCalls = new AtomicInteger();
        public final AtomicInteger reverseCalls = new AtomicInteger();

        public int getTurnLightFlashState() {
            turnCalls.incrementAndGet();
            return 1;
        }

        public int getStopLightState() {
            stopCalls.incrementAndGet();
            return 3;
        }

        public int getLightStatus(int type) {
            statusCalls.incrementAndGet();
            return 0;
        }

        public int getDayTimeLightState() {
            drlCalls.incrementAndGet();
            return 2;
        }

        public int getReversingLightState() {
            reverseCalls.incrementAndGet();
            return 2;
        }

        int total() {
            return turnCalls.get() + stopCalls.get() + statusCalls.get() + drlCalls.get() + reverseCalls.get();
        }
    }

    private final BydDataCollector collector = BydDataCollector.getInstance();
    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private final VehicleSignalHub hub = new VehicleSignalHub(clock::get);
    private final Speed speed = new Speed();
    private final Light light = new Light();
    private final String[] fields = {"signalHub", "speedDevice", "lightDevice", "hwUnitDetected", "initialized"};
    private final Object[] saved = new Object[fields.length];

    @Before
    public void useCountingDevices() throws Exception {
        for (int i = 0; i < fields.length; i++) saved[i] = field(fields[i]).get(collector);
        field("signalHub").set(collector, hub);
        field("speedDevice").set(collector, speed);
        field("lightDevice").set(collector, light);
        field("hwUnitDetected").set(collector, true);
    }

    @After
    public void restore() throws Exception {
        for (int i = 0; i < fields.length; i++) field(fields[i]).set(collector, saved[i]);
    }

    /** A minute of both feeds on a parked car: the fast sampler's 20 Hz ticks and the rails reader's 10 Hz. */
    private void aParkedMinute() {
        for (int tick = 0; tick < 1_200; tick++, clock.addAndGet(50L)) {
            if (tick % 2 == 0) {
                collector.readCurrentSpeedKmh(0L);
                collector.readBrakeNow(0L);
                collector.readStopLightRawNow(0L);
            }
            collector.readTurnNow(0L);
            if (tick % 4 == 1) {
                collector.readBeamNow(false, 0L);
                collector.readBeamNow(true, 0L);
                collector.readDrlNow(0L);
            } else if (tick % 4 == 3) {
                collector.readFogNow(false, 0L);
                collector.readFogNow(true, 0L);
                collector.readReverseLightNow(0L);
            }
            if (tick % 2 == 1) {
                collector.readSpeedNowKmh(100L);
                collector.readBrakeNow(100L);
                collector.readStopLightRawNow(100L);
            }
            if (tick % 4 == 1) collector.readTurnNow(200L);
        }
    }

    @Test
    public void aParkedMinuteWithoutAnyPushReadsTheSpeedAndTheSlowLampsOnceASecond() {
        aParkedMinute();
        // Before: the sampler's 600 speed reads (the rails took those); 300 each for the DRL and the reversing lamp
        // and 600 for the fogs, the beams' 600, and the sampler's own 600 stop-lamp and 1200 turn reads besides the
        // rails reader's 600 and 300.
        assertBetween("speed", speed.speedCalls.get(), 50, 61);
        assertBetween("drl", light.drlCalls.get(), 45, 61);
        assertBetween("reverse", light.reverseCalls.get(), 45, 61);
        // The beams still read at the sampler's rate (their device has not delivered yet), the fogs once a second.
        assertBetween("beams and fogs", light.statusCalls.get(), 600 + 90, 600 + 122);
        // The brake, the stop lamp and the turn lamps wait for their device; the rails reader takes the sampler's.
        assertEquals("brake", 600, speed.brakeCalls.get());
        assertEquals("stop lamp", 600, light.stopCalls.get());
        assertEquals("turn", 1_200, light.turnCalls.get());
    }

    @Test
    public void onceTheDevicesDeliverAParkedMinuteReadsEachSignalOnceASecond() throws Exception {
        field("initialized").set(collector, true);
        deliver("onLightsCallback", 12_345, 0);
        deliver("onSpeedCallback", 67_890, 0);
        aParkedMinute();
        assertBetween("speed", speed.speedCalls.get(), 50, 61);
        assertBetween("brake", speed.brakeCalls.get(), 50, 61);
        assertBetween("stop lamp", light.stopCalls.get(), 50, 61);
        assertBetween("turn", light.turnCalls.get(), 50, 61);
        assertBetween("beams and fogs", light.statusCalls.get(), 4 * 45, 4 * 61);
        // From about 5,700 getter calls a minute to about 450.
        assertTrue("light " + light.total(), light.total() < 600);
    }

    @Test
    public void theSpeedDevicesBrakePushOnDiLink3ReachesTheHub() throws Exception {
        field("initialized").set(collector, true);
        // The JVM's stub framework names SPEED_BRAKE_S (4101); the car's is resolved the same way.
        assertEquals(4101, BydFeatureIds.SPEED_BRAKE_S);
        deliver("onSpeedCallback", BydFeatureIds.SPEED_BRAKE_S, 35);
        assertTrue(hub.pushFed(VehicleSignalHub.BRAKE_PERCENT));
        assertEquals(35, collector.readBrakeNow(0L));
        assertEquals("served from the push", 0, speed.brakeCalls.get());
    }

    @Test
    public void everyPollSchedulerRunsTheTickThatLogsTheSignalSummary() throws Exception {
        String source = read("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java");
        int schedules = 0;
        for (int at = source.indexOf("pollScheduler.scheduleWithFixedDelay("); at >= 0;
                at = source.indexOf("pollScheduler.scheduleWithFixedDelay(", at + 1)) {
            String call = source.substring(at, source.indexOf(';', at));
            // On 2026-12-05 the ACC edge restarted the poll with a copy of its task that never logged the summary.
            String state = schedules == 0 ? "scheduledOn" : "isOn";
            assertTrue(call, call.contains("pollTick(schedulerGeneration, " + state + ", interval)"));
            schedules++;
        }
        assertEquals("startPolling and the ACC edge's restart", 2, schedules);
        int tick = source.indexOf("private void pollTick(long schedulerGeneration, boolean scheduledOn, long interval) {");
        String body = source.substring(tick, source.indexOf("\n    }\n", tick));
        assertTrue(body, body.contains("logSignalHubSummary();"));
        assertTrue(body, body.contains("VehicleTrace.poll(diagnosticStart, schedulerGeneration, interval, scheduledOn,"));
        assertFalse(body, body.contains("accIsOn"));
        // The DiLink 3/4 speed device's generic listener is the one that decodes its pushes.
        assertTrue(source.contains("BydDeviceHelper.registerListener(speedDevice, this::onSpeedCallback)"));
    }

    private void deliver(String callback, int id, int value) throws Exception {
        android.hardware.bydauto.BYDAutoEventValue v = new android.hardware.bydauto.BYDAutoEventValue();
        v.intValue = value;
        Method m = BydDataCollector.class.getDeclaredMethod(callback, String.class, Object[].class);
        m.setAccessible(true);
        m.invoke(collector, "onDataEventChanged", new Object[]{id, v});
    }

    private static void assertBetween(String what, int value, int min, int max) {
        assertTrue(what + " " + value + " not in " + min + ".." + max, value >= min && value <= max);
    }

    private static Field field(String name) throws NoSuchFieldException {
        Field f = BydDataCollector.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static String read(String path) throws Exception {
        Path p = Paths.get(path);
        if (!Files.exists(p)) p = Paths.get("..").resolve(path);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}
