package com.overdrive.app.automation.condition;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.type.IntType;
import com.overdrive.app.notifications.CategoryRegistry;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.LongToDoubleFunction;

/** Hard braking and acceleration from synthetic speed traces, at the 250 ms the dynamics poll runs at and others. */
public class HardMotionDetectorTest {
    private static final double G = HardMotionDetector.STANDARD_GRAVITY;

    /** Feeds speed(t) every {@code periodMs} from 0 to {@code endMs}; the episodes it returned. */
    private static List<Double> drive(HardMotionDetector d, long periodMs, long endMs, LongToDoubleFunction speed) {
        List<Double> episodes = new ArrayList<>();
        for (long t = 0; t <= endMs; t += periodMs) {
            Double e = d.feed(speed.applyAsDouble(t), t);
            if (e != null) episodes.add(e);
        }
        return episodes;
    }

    /** Constant {@code from} km/h, then a linear change to {@code to} over {@code ms} starting at {@code atMs}. */
    private static LongToDoubleFunction ramp(double from, double to, long atMs, long ms) {
        return t -> t <= atMs ? from : t >= atMs + ms ? to : from + (to - from) * (t - atMs) / (double) ms;
    }

    /** The g of a change of {@code dKmh} over {@code ms}. */
    private static double g(double dKmh, long ms) {
        return dKmh / 3.6 / (ms / 1000.0) / G;
    }

    @Test
    public void aHardStopFiresOneBrakingEpisodeAtItsPeak() {
        List<Double> episodes = drive(new HardMotionDetector(), 250, 6_000, ramp(100, 60, 1_000, 2_000));
        assertEquals(episodes.toString(), 1, episodes.size());
        assertEquals(g(-40, 2_000), episodes.get(0), 0.01);
        assertEquals(-0.57, episodes.get(0), 0.01);
    }

    @Test
    public void brisklySpeedingUpFiresOneAccelerationEpisode() {
        // 0 to 50 km/h in 4 s is 0.354 g, just past the 0.35 g threshold.
        List<Double> edge = drive(new HardMotionDetector(), 250, 8_000, ramp(0, 50, 500, 4_000));
        assertEquals(edge.toString(), 1, edge.size());
        assertEquals(0.354, edge.get(0), 0.005);

        // 0.36 g, clear of the edge.
        long ms = 3_000;
        double kmh = 0.36 * G * 3.6 * (ms / 1000.0);
        List<Double> clear = drive(new HardMotionDetector(), 250, 6_000, ramp(0, kmh, 500, ms));
        assertEquals(clear.toString(), 1, clear.size());
        assertEquals(0.36, clear.get(0), 0.005);
    }

    @Test
    public void ordinaryDrivingNeverFires() {
        // 0.33 g speeding up and 0.40 g slowing down are both inside the thresholds.
        double up = 0.33 * G * 3.6 * 4.0;
        assertTrue(drive(new HardMotionDetector(), 250, 8_000, ramp(0, up, 500, 4_000)).isEmpty());
        double down = 0.40 * G * 3.6 * 3.0;
        assertTrue(drive(new HardMotionDetector(), 250, 8_000, ramp(down + 10, 10, 500, 3_000)).isEmpty());
    }

    @Test
    public void speedJitterOfTwoKmhNeverFires() {
        Random random = new Random(20261208L);
        for (long period : new long[] {100, 250, 300, 400, 500, 700}) {
            HardMotionDetector d = new HardMotionDetector();
            // The worst case: flipping between +2 and -2 on every reading.
            assertTrue("alternating at " + period + " ms",
                    drive(d, period, 120_000, t -> 60 + ((t / period) % 2 == 0 ? 2 : -2)).isEmpty());
            d.reset();
            assertTrue("random at " + period + " ms",
                    drive(d, period, 120_000, t -> 60 + (random.nextDouble() * 4 - 2)).isEmpty());
        }
    }

    @Test
    public void aGapOfMoreThanASecondIsNotAReading() {
        HardMotionDetector d = new HardMotionDetector();
        assertEquals(null, d.feed(100, 0));
        assertEquals(null, d.feed(100, 250));
        // 1.5 s without a reading, then 40 km/h less: 0.75 g if it were a reading.
        List<Double> episodes = new ArrayList<>();
        for (long t = 1_750; t <= 6_000; t += 250) {
            Double e = d.feed(60, t);
            if (e != null) episodes.add(e);
        }
        assertTrue(episodes.toString(), episodes.isEmpty());
    }

    @Test
    public void aSingleJumpInTheReadingIsNotAnEpisode() {
        // One reading 8 km/h lower (0.45 g over half a second), then steady: past the threshold too briefly.
        List<Double> episodes = drive(new HardMotionDetector(), 250, 5_000, t -> t < 2_000 ? 68 : 60);
        assertTrue(episodes.toString(), episodes.isEmpty());
    }

    @Test
    public void twoHardStopsAreTwoEpisodes() {
        LongToDoubleFunction twice = t -> t < 5_000
                ? ramp(100, 60, 500, 2_000).applyAsDouble(t)
                : ramp(60, 20, 6_000, 2_000).applyAsDouble(t);
        List<Double> episodes = drive(new HardMotionDetector(), 250, 12_000, twice);
        assertEquals(episodes.toString(), 2, episodes.size());
        assertTrue(episodes.get(0) < 0 && episodes.get(1) < 0);
    }

    @Test
    public void anEpisodeCutShortByAGapStillCountsOnce() {
        HardMotionDetector d = new HardMotionDetector();
        LongToDoubleFunction stop = ramp(100, 40, 0, 3_000);
        List<Double> episodes = new ArrayList<>();
        for (long t = 0; t <= 2_000; t += 250) {
            Double e = d.feed(stop.applyAsDouble(t), t);
            if (e != null) episodes.add(e);
        }
        assertTrue(episodes.isEmpty());
        // The readings stop for 2 s mid-stop: the episode already held, so it is reported at the next reading.
        Double late = d.feed(40, 4_000);
        assertNotNull(late);
        assertTrue(late < -0.5);
        for (long t = 4_250; t <= 8_000; t += 250) assertEquals(null, d.feed(40, t));
    }

    @Test
    public void notAReadingIsSkipped() {
        HardMotionDetector d = new HardMotionDetector();
        assertEquals(null, d.feed(Double.NaN, 0));
        assertEquals(null, d.feed(-1, 250));
        assertEquals(null, d.feed(Double.POSITIVE_INFINITY, 500));
        assertTrue(drive(d, 250, 3_000, t -> 50).isEmpty());
    }

    @Test
    public void theSignalsAreAdvertisedInHundredthsOfAG() {
        Conditions conditions = new Conditions();
        for (EventData key : new EventData[] {BydEvent.HARD_BRAKE, BydEvent.HARD_ACCEL}) {
            EventCondition c = conditions.getCondition(key.getType());
            assertNotNull(key.getType(), c);
            assertTrue(conditions.isAdvertised(key.getType()));
            assertEquals(key, c.eventData(key.toJson()));
            IntType value = (IntType) c.getValue();
            assertTrue(value.isValidValue(45) && value.isValidValue(150) && !value.isValidValue(151));
        }
        assertEquals("drive", com.overdrive.app.automation.AutomationCategories.forId("hardBrake"));
        assertEquals("drive", com.overdrive.app.automation.AutomationCategories.forId("hardAccel"));
    }

    @Test
    public void theDrivingAlertCategoriesAreRegistered() throws Exception {
        CategoryRegistry registry = CategoryRegistry.parse(read("src/main/assets/notifications-categories.json"));
        CategoryRegistry.Entry warn = registry.get(CategoryRegistry.DRIVING_ALERTS);
        CategoryRegistry.Entry critical = registry.get(CategoryRegistry.DRIVING_ALERTS_CRITICAL);
        assertNotNull(warn);
        assertNotNull(critical);
        assertEquals("warn", warn.severity);
        assertEquals(false, warn.bypassQuietHours);
        assertEquals("critical", critical.severity);
        assertEquals(true, critical.bypassQuietHours);
        assertEquals("Driving", warn.group);
        assertEquals("Driving", critical.group);
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path inApp = current.resolve("app").resolve(relativePath);
            if (Files.isRegularFile(inApp)) {
                return new String(Files.readAllBytes(inApp), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
