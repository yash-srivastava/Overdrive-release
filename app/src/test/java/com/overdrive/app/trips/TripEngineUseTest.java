package com.overdrive.app.trips;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/** Whether a hybrid's engine ran on a trip: its electric figure then covers only part of the way. */
public class TripEngineUseTest {
    private static TripRecord hybrid() {
        TripRecord t = new TripRecord();
        t.isPhev = true;
        t.fuelPctStart = 60;
        t.fuelPctEnd = 60;
        return t;
    }

    @Test
    public void anElectricCarHasNone() {
        assertEquals(Boolean.FALSE, new TripRecord().engineRan());
    }

    @Test
    public void runningSecondsLitresOrTheGaugeShowIt() {
        TripRecord seconds = hybrid();
        seconds.iceSecondsAtomic.set(30);
        assertEquals(Boolean.TRUE, seconds.engineRan());

        TripRecord litres = hybrid();
        litres.litresUsed = 0.2;
        assertEquals(Boolean.TRUE, litres.engineRan());

        TripRecord gauge = hybrid();
        gauge.fuelPctEnd = 58;
        assertEquals(Boolean.TRUE, gauge.engineRan());
    }

    @Test
    public void aWobbleOfTheGaugeIsNotTheEngine() {
        TripRecord t = hybrid();
        t.fuelPctEnd = 59;
        t.litresUsed = 0.05;
        assertEquals(Boolean.FALSE, t.engineRan());
    }

    @Test
    public void aHybridWithoutAFuelReadingIsNotKnown() {
        TripRecord t = hybrid();
        t.fuelPctStart = -1;
        t.fuelPctEnd = -1;
        assertNull(t.engineRan());
        // the litre counter alone is a reading too
        t.fuelConStart = 120.5;
        assertEquals(Boolean.FALSE, t.engineRan());
    }
}
