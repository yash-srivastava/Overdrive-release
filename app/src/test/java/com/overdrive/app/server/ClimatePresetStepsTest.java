package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ClimatePresetStepsTest {
    /** A head unit that takes only the last of the writes that come within {@code window} ms. */
    private static final class Car implements ClimatePresetSteps.Clock {
        long now, window = 100;
        private String pending;
        private long pendingAt;
        final java.util.Set<String> has = new java.util.HashSet<>();
        int writes;

        void write(String setting) {
            land();
            pending = setting;
            pendingAt = now;
            writes++;
        }

        void land() {
            if (pending != null && now - pendingAt >= window) {
                has.add(pending);
                pending = null;
            }
        }

        ClimatePresetSteps.Step step(String setting) {
            return new ClimatePresetSteps.Step() {
                @Override public boolean send() {
                    write(setting);
                    return true;
                }

                @Override public Boolean holds() {
                    land();
                    return has.contains(setting);
                }
            };
        }

        @Override public long now() {
            return now;
        }

        @Override public void sleep(long ms) {
            now += ms;
        }
    }

    @Test
    public void everySettingLandsOnACarThatDropsQuickWrites() throws Exception {
        Car car = new Car();
        // The start: the temperature right before the climate power.
        car.write("temperature");
        car.write("power");
        ClimatePresetSteps steps = new ClimatePresetSteps(car);
        assertTrue(steps.confirm(car.step("temperature")));
        for (String setting : new String[] {"driver", "passenger", "wheel"}) assertTrue(steps.run(car.step(setting)));
        assertEquals("[driver, passenger, power, temperature, wheel]", new java.util.TreeSet<>(car.has).toString());
        assertEquals("the temperature again, the rest once", 6, car.writes);
    }

    @Test
    public void aSettingThatNeverTakesIsReportedInTime() throws Exception {
        Car car = new Car();
        car.window = Long.MAX_VALUE;
        ClimatePresetSteps steps = new ClimatePresetSteps(car);
        for (int i = 0; i < 5; i++) assertFalse(steps.run(car.step("seat" + i)));
        assertTrue("a button waits for this: " + car.now, car.now <= ClimatePresetSteps.BUDGET_MS * 2);
    }

    @Test
    public void aCarThatCannotTellIsBelieved() throws Exception {
        Car car = new Car();
        int[] sends = new int[1];
        assertTrue(new ClimatePresetSteps(car).run(new ClimatePresetSteps.Step() {
            @Override public boolean send() {
                sends[0]++;
                return true;
            }

            @Override public Boolean holds() {
                return null;
            }
        }));
        assertEquals(1, sends[0]);
        assertEquals("but the next write still waits", ClimatePresetSteps.SETTLE_MS, car.now);
    }

    @Test
    public void aRefusedWriteIsNotRepeated() throws Exception {
        assertFalse(new ClimatePresetSteps(new Car()).run(new ClimatePresetSteps.Step() {
            @Override public boolean send() {
                return false;
            }

            @Override public Boolean holds() {
                throw new AssertionError("not asked");
            }
        }));
    }
}
