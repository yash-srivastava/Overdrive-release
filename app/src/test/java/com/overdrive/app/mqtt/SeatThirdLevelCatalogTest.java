package com.overdrive.app.mqtt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import com.overdrive.app.automation.type.EnumType;
import com.overdrive.app.automation.value.Label;
import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.byd.routing.VehicleCommandRouter;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicReference;

/**
 * seat-levels: the seat selects take "max", a seat's third level, only on a seat whose top level is 3; Home Assistant's
 * options and the automation editor's stay off/low/high, so a car with two levels never offers a third.
 */
public class SeatThirdLevelCatalogTest {

    @Test
    public void maxIsTheThirdLevelOnlyWhereTheSeatHasOne() {
        assertEquals(3, VehicleControlCatalog.seatLevel("max", () -> 3));
        assertEquals(3, VehicleControlCatalog.seatLevel(" MAX ", () -> 3));
        assertEquals(-1, VehicleControlCatalog.seatLevel("max", () -> 2));
    }

    @Test
    public void theUsualWordsAreUnchanged() {
        // the usual words never ask for the seat's top level
        java.util.function.IntSupplier never = () -> { throw new AssertionError("top asked"); };
        assertEquals(0, VehicleControlCatalog.seatLevel("off", never));
        assertEquals(1, VehicleControlCatalog.seatLevel("low", never));
        assertEquals(2, VehicleControlCatalog.seatLevel("high", never));
        assertEquals(2, VehicleControlCatalog.seatLevel("medium", never));
        assertEquals(-1, VehicleControlCatalog.seatLevel("hot", never));
        assertEquals(-1, VehicleControlCatalog.seatLevel("", never));
        assertEquals(-1, VehicleControlCatalog.seatLevel(null, never));
    }

    @Test
    public void theSelectsStateForAThirdLevelIsHigh() {
        assertEquals("off", VehicleControlCatalog.seatOption(0));
        assertEquals("low", VehicleControlCatalog.seatOption(1));
        assertEquals("high", VehicleControlCatalog.seatOption(2));
        assertEquals("high", VehicleControlCatalog.seatOption(3));
    }

    @Test
    public void anUnlistedWordIsTakenButNeverOffered() throws Exception {
        EnumType e = new EnumType(new Label("payload", "automation.state"),
                new Label("off", "automation.off"), new Label("high", "automation.high")).alsoAccepts("max");
        assertTrue(e.isValidValue("off"));
        assertTrue(e.isValidValue("max"));
        assertFalse(e.isValidValue("medium"));
        JSONArray offered = new JSONArray();
        for (Label l : e.getOptions()) offered.put(l.getId());
        assertEquals("[\"off\",\"high\"]", offered.toString());
        JSONObject schema = e.toJson();
        assertFalse(schema.toString().contains("\"max\""));
    }

    /** Runs [body] with a fresh collector whose snapshot reads [heat] and [cool] (driver, passenger). */
    private static void withSeats(int[] heat, int[] cool, Runnable body) throws Exception {
        Field instance = BydDataCollector.class.getDeclaredField("instance");
        instance.setAccessible(true);
        Object previous = instance.get(null);
        try {
            Constructor<BydDataCollector> constructor = BydDataCollector.class.getDeclaredConstructor();
            constructor.setAccessible(true);
            BydDataCollector collector = constructor.newInstance();
            Field snapshotField = BydDataCollector.class.getDeclaredField("snapshot");
            snapshotField.setAccessible(true);
            @SuppressWarnings("unchecked")
            AtomicReference<BydVehicleData> snapshots =
                    (AtomicReference<BydVehicleData>) snapshotField.get(collector);
            snapshots.set(new BydVehicleData.Builder().seatHeat(heat).seatCool(cool).build());
            instance.set(null, collector);
            body.run();
        } finally {
            instance.set(null, previous);
        }
    }

    @Test
    public void maxReachesTheSeatThatHasItAndOnlyThatSeat() throws Exception {
        // the driver's seat reads its third level of both (core published 3), the passenger's never did
        withSeats(new int[] {3, 0}, new int[] {3, 0}, () -> {
            VehicleControlCatalog.ControlAction heat = VehicleControlCatalog.get("seat_heat_driver")
                    .toAction(null, "max", null);
            assertNotNull("driver heat takes max", heat);
            VehicleCommandRouter.SeatHeatCommand h = (VehicleCommandRouter.SeatHeatCommand) heat.command;
            assertEquals(3, h.sdkLevel());
            assertEquals(2, h.level); // what a cloud composite would carry: it has no third level
            VehicleControlCatalog.ControlAction vent = VehicleControlCatalog.get("seat_vent_driver")
                    .toAction(null, "MAX", null);
            assertNotNull("driver ventilation takes max", vent);
            assertEquals(3, ((VehicleCommandRouter.SeatVentCommand) vent.command).sdkLevel());
            // the passenger's seat proved nothing: max is refused, the usual words still work
            assertNull(VehicleControlCatalog.get("seat_heat_passenger").toAction(null, "max", null));
            assertNull(VehicleControlCatalog.get("seat_vent_passenger").toAction(null, "max", null));
            assertNotNull(VehicleControlCatalog.get("seat_vent_passenger").toAction(null, "high", null));
        });
    }

    @Test
    public void aCloudCompositeCarriesAThirdLevelAsHigh() {
        // the cloud has no third level: its composite keeps high (the SDK write is the seat's own level)
        VehicleCommandRouter.SeatVentCommand max =
                new VehicleCommandRouter.SeatVentCommand(1, 3, 0, 3, 0, 0, true, 0L);
        assertEquals(2, max.level);
        assertEquals(2, max.driverVent);
        assertEquals(3, max.sdkLevel());
        VehicleCommandRouter.SeatHeatCommand heat =
                new VehicleCommandRouter.SeatHeatCommand(2, 3, 0, 0, 3, 0, true, 0L);
        assertEquals(2, heat.level);
        assertEquals(2, heat.passengerHeat);
        assertEquals(3, heat.sdkLevel());
    }
}
