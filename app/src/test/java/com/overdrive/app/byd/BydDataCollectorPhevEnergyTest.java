package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.abrp.SohEstimator;
import com.overdrive.app.monitor.SocHistoryDatabase;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * #2192: an Atto 2 DM-i (18 kWh) whose getBatteryPowerHEV said 9.30 at every charge level from 25 to 33%. The first
 * poll took it before the SOC was known, and it stayed for good because every later reading was rejected.
 */
public class BydDataCollectorPhevEnergyTest {

    public static final class Bodywork {
        public double hev = 9.30;
        public double getBatteryPowerHEV() { return hev; }
        public double getBatteryCapacity() { return 54; }
    }

    public static final class Power {
        public double ev = 128;
        public double getBatteryRemainPowerEV() { return ev; }
    }

    /** Ten times the SOC, as on the reporter's car. */
    public static final class Statistic {
        public int remaining = 290;
        public int getRemainingBatteryPower() { return remaining; }
    }

    private final Bodywork bodywork = new Bodywork();
    private final Power power = new Power();
    private final Statistic statistic = new Statistic();
    private BydDataCollector collector;
    private Object previousEstimator;

    @Before
    public void setUp() throws Exception {
        Constructor<BydDataCollector> constructor = BydDataCollector.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        collector = constructor.newInstance();
        set(collector, "bodyworkDevice", bodywork);
        set(collector, "powerDevice", power);
        set(collector, "statisticDevice", statistic);
        set(collector, "cachedDrivetrain", BydDataCollector.DRIVETRAIN_PHEV);
        set(collector, "establishedDrivetrain", BydDataCollector.DRIVETRAIN_PHEV);
        set(collector, "lastDrivetrainProbeMs", System.currentTimeMillis());
        previousEstimator = field(SocHistoryDatabase.getInstance(), "sohEstimator").get(SocHistoryDatabase.getInstance());
    }

    @After
    public void tearDown() throws Exception {
        set(SocHistoryDatabase.getInstance(), "sohEstimator", previousEstimator);
    }

    private void packSize(double kwh) throws Exception {
        Constructor<SohEstimator> constructor = SohEstimator.class.getDeclaredConstructor(File.class);
        constructor.setAccessible(true);
        SohEstimator estimator = constructor.newInstance(new File("unused.properties"));
        set(estimator, "nominalCapacityKwh", kwh);
        set(SocHistoryDatabase.getInstance(), "sohEstimator", estimator);
    }

    /** One poll's energy step at {@code soc}, on top of the snapshot before it. */
    private BydVehicleData poll(BydVehicleData previous, double soc) throws Exception {
        statistic.remaining = Double.isNaN(soc) ? 290 : (int) Math.round(soc * 10);
        BydVehicleData.Builder b = previous.toBuilder().socPercent(soc);
        Method method = BydDataCollector.class.getDeclaredMethod("collectBodywork", BydVehicleData.Builder.class);
        method.setAccessible(true);
        method.invoke(collector, b);
        return b.build();
    }

    @Test
    public void aReadingIsNotTakenBeforeTheChargeLevelIsKnown() throws Exception {
        for (double size : new double[] {18.0, 45.1}) {
            packSize(size);
            BydVehicleData first = poll(new BydVehicleData.Builder().build(), Double.NaN);
            assertTrue("at start, " + size + " kWh", Double.isNaN(first.remainKwh));
            assertEquals("still shown for diagnosis", 9.30, first.socHevPercent, 0.001);
        }
    }

    @Test
    public void theReportersReadingNeverStaysWhileTheChargeLevelMoves() throws Exception {
        packSize(18.0);
        BydVehicleData data = poll(new BydVehicleData.Builder().build(), Double.NaN);
        for (int soc = 25; soc <= 33; soc++) {
            data = poll(data, soc);
            assertTrue(soc + "%", Double.isNaN(data.remainKwh));
        }
        // With the electric Atto 2's 45.1 kWh it does fit up to 27%, and goes once it no longer does.
        packSize(45.1);
        for (int soc = 25; soc <= 33; soc++) {
            data = poll(data, soc);
            assertEquals(soc + "%", soc <= 27 ? 9.30 : Double.NaN, data.remainKwh, 0.001);
        }
    }

    @Test
    public void aGenuineReadingReplacesItAndIsKeptWhileItFits() throws Exception {
        packSize(18.0);
        BydVehicleData data = poll(new BydVehicleData.Builder().remainKwh(9.30).build(), 29);
        assertTrue(Double.isNaN(data.remainKwh));
        power.ev = 2.61; // half the pack's 5.22 kWh, as this getter reports on a PHEV
        data = poll(data, 29);
        assertEquals(5.22, data.remainKwh, 0.001);
        power.ev = 0; // the engine runs and the getter goes quiet
        assertEquals(5.22, poll(data, 28).remainKwh, 0.001);
        assertTrue("too much for 24%", Double.isNaN(poll(data, 24).remainKwh));
        assertEquals("the SOC is gone, not the reading", 5.22, poll(data, Double.NaN).remainKwh, 0.001);
    }

    @Test
    public void aKeptReadingIsJudgedByThePackSize() {
        assertTrue(BydDataCollector.fitsPhevPack(16.5, 77, 21.5));
        assertTrue("a small pack", BydDataCollector.fitsPhevPack(3.9, 50, 7.8));
        assertTrue("a worn pack", BydDataCollector.fitsPhevPack(7.0, 50, 18.0));
        assertFalse("frozen at full charge", BydDataCollector.fitsPhevPack(22.4, 77, 21.5));
        assertFalse(BydDataCollector.fitsPhevPack(9.30, 29, 18.0));
        assertTrue("no size known", BydDataCollector.fitsPhevPack(3.9, 50, 0));
        assertFalse("no size known", BydDataCollector.fitsPhevPack(84.1, 20, 0));
        assertTrue("nothing to check", BydDataCollector.fitsPhevPack(Double.NaN, 50, 18.0));
        assertTrue("no SOC", BydDataCollector.fitsPhevPack(9.30, Double.NaN, 18.0));
    }

    private static void set(Object target, String name, Object value) throws Exception {
        field(target, name).set(target, value);
    }

    private static Field field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
