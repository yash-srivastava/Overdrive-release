package com.overdrive.app.byd.routing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;

import org.junit.Test;

public class VehicleCommandSerializationTest {

    @Test
    public void localCommandsRoundTripAcrossTheAppProcessBoundary() throws Exception {
        VehicleCommandRouter.SeatHeatCommand original =
                new VehicleCommandRouter.SeatHeatCommand(
                        2, 2, 0, 1, 2, 0, true, 1234L);

        Object decoded = roundTrip(original);

        assertTrue(decoded instanceof VehicleCommandRouter.SeatHeatCommand);
        VehicleCommandRouter.SeatHeatCommand command =
                (VehicleCommandRouter.SeatHeatCommand) decoded;
        assertEquals(original.name(), command.name());
        assertEquals(2, command.position);
        assertEquals(2, command.level);
        assertEquals(2, command.passengerHeat);
    }

    @Test
    public void preconditioningUnlockCrossesBridgeWithoutItsDaemonCloudAuthority() throws Exception {
        Object daemonOnly = new Object();
        VehicleCommandRouter.UnlockCommand original = new VehicleCommandRouter.UnlockCommand(false,
                vin -> daemonOnly.toString().equals(vin));
        VehicleCommandRouter.UnlockCommand copy = (VehicleCommandRouter.UnlockCommand) roundTrip(original);
        assertEquals("unlock", copy.name());
        assertFalse(copy.executeViaCloud(null, "unavailable").success);
        assertFalse(copy.executeViaSdk(null)); // No authorized DiLink 5 request in this thread.
    }

    private static Object roundTrip(VehicleCommandRouter.VehicleCommand original) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
            output.writeObject(original);
        }
        try (ObjectInputStream input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            return input.readObject();
        }
    }
}
