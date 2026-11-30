package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

public class VehicleSignalHubTest {

    @Test
    public void servesOnlyFreshSamplesInTheSameUnit() {
        AtomicLong now = new AtomicLong(1_000L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.offer(VehicleSignalHub.SPEED_KMH, 72.5, 1.0, 900L);
        hub.offer(VehicleSignalHub.GEAR, 4.0, 1.0, 950L);

        assertEquals(72.5, hub.fresh(VehicleSignalHub.SPEED_KMH, 1.0, 100L), 0.0);
        assertEquals(4.0, hub.fresh(VehicleSignalHub.GEAR, 1.0, 50L), 0.0);
        assertTrue(Double.isNaN(hub.fresh(VehicleSignalHub.SPEED_KMH, 1.60934, 150L)));
        assertTrue(Double.isNaN(hub.fresh(VehicleSignalHub.GEAR, 1.0, 49L)));

        now.set(1_001L);
        assertTrue(Double.isNaN(hub.fresh(VehicleSignalHub.GEAR, 1.0, 50L)));
    }

    @Test
    public void olderSamplesCannotReplaceNewerObservations() {
        AtomicLong now = new AtomicLong(2_000L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.offer(VehicleSignalHub.GEAR, 4.0, 1.0, 1_990L);
        hub.offer(VehicleSignalHub.GEAR, 2.0, 1.0, 1_980L);

        assertEquals(4.0, hub.fresh(VehicleSignalHub.GEAR, 1.0, 20L), 0.0);
    }

    @Test
    public void invalidSamplesAreNotPublished() {
        AtomicLong now = new AtomicLong(3_000L);
        VehicleSignalHub hub = new VehicleSignalHub(now::get);
        hub.offer(VehicleSignalHub.GEAR, Double.NaN, 1.0, 3_000L);
        hub.offer(VehicleSignalHub.GEAR, Double.POSITIVE_INFINITY, 1.0, 3_000L);

        assertTrue(Double.isNaN(hub.fresh(VehicleSignalHub.GEAR, 1.0, 0L)));
    }
}
