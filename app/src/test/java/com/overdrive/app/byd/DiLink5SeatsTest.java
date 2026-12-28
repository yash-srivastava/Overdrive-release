package com.overdrive.app.byd;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.rails.host.RailsSeatRouteAccess;
import com.overdrive.rails.CommandResult;
import com.overdrive.rails.VehicleCommand;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * #1844: Sealion 7 (DiLink 5, RHD) seat memory, seat climate readback, and seat sides; the drive side on DiLink 3 too,
 * and heat kept apart from ventilation from the rails to the car and back.
 */
public class DiLink5SeatsTest {

    @Test
    public void seatMemoryNeverInfersSuccessFromAVoidCall() {
        // Dispatch: a void recall that returned normally was sent; int answers are classified.
        assertEquals(DiLink5VehicleReadiness.Outcome.ACCEPTED, BydDataCollector.seatMemoryDispatchOutcome(null));
        assertEquals(DiLink5VehicleReadiness.Outcome.ACCEPTED, BydDataCollector.seatMemoryDispatchOutcome(0));
        assertEquals(DiLink5VehicleReadiness.Outcome.UNCERTAIN, BydDataCollector.seatMemoryDispatchOutcome(-10));
        // Success: the car's callback decides; without it only an int 0 counts.
        assertFalse(BydDataCollector.seatMemoryWriteSucceeded(null, false, Integer.MIN_VALUE));
        assertTrue(BydDataCollector.seatMemoryWriteSucceeded(null, true, 0));
        assertTrue(BydDataCollector.seatMemoryWriteSucceeded(0, false, Integer.MIN_VALUE));
        assertFalse(BydDataCollector.seatMemoryWriteSucceeded(0, true, 5));
    }

    @Test
    public void passengerLevelIsReadFromTheNotL1PEncoding() {
        // The reporter's write: low ventilation, read back as notL1P=2.
        assertEquals(1, BydDataCollector.seatClimateLevel(2));
        assertEquals(0, BydDataCollector.seatClimateLevel(1));
        assertEquals(2, BydDataCollector.seatClimateLevel(3));
        assertEquals(BydVehicleData.UNAVAILABLE, BydDataCollector.seatClimateLevel(0));
        assertEquals(BydVehicleData.UNAVAILABLE, BydDataCollector.seatClimateLevel(null));
    }

    @Test
    public void onlyTheCarsOwnAnswerMovesTheDriverRight() {
        // DiLink 5: the steering-wheel setting (the Thai Sealion 7 of #1844 reads 1), whatever the market says.
        assertEquals(Boolean.TRUE, DriveSide.resolve("1", null, null));
        assertEquals(Boolean.TRUE, DriveSide.resolve(" 1 ", "49", null));
        assertEquals(Boolean.FALSE, DriveSide.resolve("0", "66", "66"));
        // DiLink 3 has no such setting: BYD's DiCar seats the driver by market, as the Seal's car settings do.
        assertEquals(Boolean.TRUE, DriveSide.resolve(null, "91", null)); // India
        assertEquals(Boolean.TRUE, DriveSide.resolve("", "44", null)); // UK
        assertEquals(Boolean.TRUE, DriveSide.resolve(null, "-1", "66")); // the persisted code when the live one is unset
        assertEquals(Boolean.TRUE, DriveSide.resolve(null, " 852 ", null)); // Hong Kong
        assertEquals(Boolean.FALSE, DriveSide.resolve(null, "49", null)); // Germany
        assertEquals(Boolean.FALSE, DriveSide.resolve(null, "86", "91")); // the live code wins
        // A car that says neither: the caller keeps its fallback (the page left-hand drive, the rails driveSide).
        assertNull(DriveSide.resolve(null, null, null));
        assertNull(DriveSide.resolve("", "-1", ""));
        assertNull(DriveSide.resolve("2", "x", null));
    }

    @Test
    public void theMarketsAreDiCarsRightHandDriveCodes() {
        // CountryCodeUtils.getDriveSeat on a DiLink 3 Seal's DiCarServer: these 40 calling codes answer 4 (right).
        int[] dicar = {27, 44, 60, 61, 62, 64, 65, 66, 81, 91, 92, 94, 230, 248, 254, 255, 256, 258, 260, 263, 264,
                267, 353, 356, 357, 592, 597, 673, 852, 853, 880, 960, 975, 977, 1246, 1268, 1345, 1758, 1868, 1876};
        assertArrayEquals(dicar, DriveSide.RHD_COUNTRIES);
        for (int code : dicar) assertTrue(String.valueOf(code), DriveSide.rhdCountry(code));
        for (int code : new int[] {1, 7, 31, 33, 34, 39, 46, 47, 49, 52, 55, 56, 57, 63, 82, 84, 86, 886, 971, 972}) {
            assertFalse(String.valueOf(code), DriveSide.rhdCountry(code));
        }
    }

    @Test
    public void railsSeatCommandsKeepHeatAndVentilationApartAndNumberTheDriverFirst() {
        // Seat 0 is the driver (the car's position 1), 1 the passenger (2), whichever side the wheel is on.
        assertArrayEquals(new String[] {"/api/vehicle/seat", "{\"action\":\"heating\",\"position\":1,\"level\":2}"},
                RailsSeatRouteAccess.route(VehicleCommand.seat(VehicleCommand.SEAT_SET_HEAT, 0, 2)));
        assertArrayEquals(new String[] {"/api/vehicle/seat", "{\"action\":\"heating\",\"position\":2,\"level\":1}"},
                RailsSeatRouteAccess.route(VehicleCommand.seat(VehicleCommand.SEAT_SET_HEAT, 1, 1)));
        assertArrayEquals(new String[] {"/api/vehicle/seat", "{\"action\":\"ventilation\",\"position\":1,\"level\":1}"},
                RailsSeatRouteAccess.route(VehicleCommand.seat(VehicleCommand.SEAT_SET_VENT, 0, 1)));
        assertArrayEquals(new String[] {"/api/vehicle/seat", "{\"action\":\"ventilation\",\"position\":2,\"level\":0}"},
                RailsSeatRouteAccess.route(VehicleCommand.seat(VehicleCommand.SEAT_SET_VENT, 1, 0)));
        // seat-levels: a third level goes to the seat route, which takes it only on a seat that proved one.
        assertArrayEquals(new String[] {"/api/vehicle/seat", "{\"action\":\"heating\",\"position\":1,\"level\":3}"},
                RailsSeatRouteAccess.route(VehicleCommand.seat(VehicleCommand.SEAT_SET_HEAT, 0, 3)));
        assertArrayEquals(new String[] {"/api/vehicle/seat", "{\"action\":\"ventilation\",\"position\":2,\"level\":3}"},
                RailsSeatRouteAccess.route(VehicleCommand.seat(VehicleCommand.SEAT_SET_VENT, 1, 3)));
        // The bar's Seat memory key: the Vehicle screen's memory tiles' own request (a memory position, not a seat).
        assertArrayEquals(new String[] {"/api/vehicle/seat", "{\"action\":\"position\",\"position\":1}"},
                RailsSeatRouteAccess.route(VehicleCommand.seatMemory(false, 1)));
        assertArrayEquals(new String[] {"/api/vehicle/seat", "{\"action\":\"save\",\"position\":2}"},
                RailsSeatRouteAccess.route(VehicleCommand.seatMemory(true, 2)));
    }

    @Test
    public void aSeatMemoryHoldReachesTheLauncherAsWhyNothingWasSent() {
        // The seat route's hold codes, as the bar's Seat memory key hears them over the rails.
        assertEquals(CommandResult.REASON_MOVING,
                RailsSeatRouteAccess.holdReason(Sealion7SeatMemory.holdCode(Sealion7SeatMemory.Gate.MOVING)));
        assertEquals(CommandResult.REASON_BUSY,
                RailsSeatRouteAccess.holdReason(Sealion7SeatMemory.holdCode(Sealion7SeatMemory.Gate.JUST_SENT)));
        assertEquals(CommandResult.REASON_BUSY,
                RailsSeatRouteAccess.holdReason(Sealion7SeatMemory.holdCode(Sealion7SeatMemory.Gate.UNKNOWN_RECENT)));
        assertEquals(CommandResult.REASON_BUSY, RailsSeatRouteAccess.holdReason(BydDataCollector.SEAT_MEMORY_HOLD_BUSY));
        assertEquals(CommandResult.REASON_NEEDS_POWER,
                RailsSeatRouteAccess.holdReason(BydDataCollector.SEAT_MEMORY_HOLD_CAR_OFF));
        // Any other reply keeps its usual reason (blocked, unsupported, failed).
        assertEquals(-1, RailsSeatRouteAccess.holdReason(""));
        assertEquals(-1, RailsSeatRouteAccess.holdReason(null));
        assertEquals(-1, RailsSeatRouteAccess.holdReason("not_confirmed_parked"));
    }

    @Test
    public void heatAndVentilationStayApartFromTheRailsToTheCarAndBack() throws Exception {
        // Read-back: the rails confirm a heat command on the heating getter, a vent command on the ventilating one.
        String rails = read("app/src/main/java/com/overdrive/app/rails/host/RailsCommandRunner.java");
        assertTrue(rails.contains("String action = c.type == VehicleCommand.SEAT_SET_HEAT ? \"heating\" : \"ventilation\";"));
        assertTrue(rails.contains(
                "return same(col.readSeatClimateNow(c.type == VehicleCommand.SEAT_SET_HEAT, c.intArg + 1), c.intArg2);"));
        // The launcher's snapshot: heat from the car's heating levels, vent from its ventilation (cool) levels.
        String source = read("app/src/main/java/com/overdrive/app/rails/host/DaemonVehicleSource.java");
        assertTrue(source.contains("seat(out.seatHeat, vd.seatHeat);"));
        // (a DiLink 3/4 zero counts only from a complete seat read: SeatVentReadingTest)
        assertTrue(source.contains("seatVent(out.seatVent, vd.seatCool, di5, vd.seatClimateAtMs);"));
        // The seat route: ventilation is the vent command, anything else (heating) the heat command.
        String handler = read("app/src/main/java/com/overdrive/app/server/VehicleControlApiHandler.java");
        String seat = between(handler, "private static void handleSeat(OutputStream out, String body)",
                "private static void handleLights(");
        assertTrue(seat.contains("if (\"ventilation\".equals(action)) {\n"
                + "                    cmd = new VehicleCommandRouter.SeatVentCommand(position, level,"));
        assertTrue(seat.contains("} else {\n"
                + "                    cmd = new VehicleCommandRouter.SeatHeatCommand(position, level,"));
        String router = read("app/src/main/java/com/overdrive/app/byd/routing/VehicleCommandRouter.java");
        assertTrue(router.contains(
                "public boolean executeViaSdk(BydDataCollector c) { return c.setSeatHeating(position, sdkLevel); }"));
        assertTrue(router.contains(
                "public boolean executeViaSdk(BydDataCollector c) { return c.setSeatVentilation(position, sdkLevel); }"));
        // The SDK calls, named as BYD names them on DiLink 3 and DiLink 5 (seat 1 driver, 2 passenger).
        String collector = read("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java");
        String heating = between(collector, "public boolean setSeatHeating(int position, int level) {",
                "public boolean setSeatVentilation(int position, int level) {");
        assertTrue(heating.contains("\"setSeatHeatingState\", position, normalizedLevel"));
        assertFalse(heating.contains("Ventilat"));
        // seat-levels: both writes cap at the seat's top as the write's process knows it (DiLink 5's app process takes
        // the level the daemon's seat route already checked)
        assertTrue(heating.contains("Math.min(level, seatTopForWrite(position, true)) + 1"));
        String venting = between(collector, "public boolean setSeatVentilation(int position, int level) {",
                "private boolean confirmSeatClimateWrite(");
        assertTrue(venting.contains("getMethod(\"setSeatVentilatingState\", int.class, int.class)"));
        assertTrue(venting.contains("Math.min(level, seatTopForWrite(position, false)) + 1"));
        assertTrue(venting.contains("readSeatClimateNow(false, position)"));
        assertFalse(venting.contains("setSeatHeatingState"));
        String readNow = between(collector, "public int readSeatClimateNow(boolean heat, int area) {",
                "public int readPowerLevelNow() {");
        assertTrue(readNow.contains("heat ? bridge.seatHeat : bridge.seatCool"));
        assertTrue(readNow.contains("String getter = heat ? \"getSeatHeatingState\" : \"getSeatVentilatingState\";"));
        String settings = between(collector, "private void collectSettings(BydVehicleData.Builder b) {",
                "b.seatHeat(seatHeat).seatCool(seatCool);");
        assertTrue(settings.contains("Object heat = BydDeviceHelper.callGetter(settingDevice, \"getSeatHeatingState\", i + 1);"));
        assertTrue(settings.contains("Object cool = BydDeviceHelper.callGetter(settingDevice, \"getSeatVentilatingState\", i + 1);"));
        assertTrue(collector.contains("if (eventId == BydFeatureIds.SET_DRIVER_SEAT_HEATING_STATE)         heat[0] = normalized;"));
        assertTrue(collector.contains("else if (eventId == BydFeatureIds.SET_DRIVER_SEAT_VENTILATING_STATE) cool[0] = normalized;"));
        assertTrue(collector.contains("else if (eventId == BydFeatureIds.SET_PASSENGER_SEAT_HEATING_STATE) heat[1] = normalized;"));
        assertTrue(collector.contains("else if (eventId == BydFeatureIds.SET_PASSENGER_SEAT_VENTILATING_STATE) cool[1] = normalized;"));
    }

    @Test
    public void thePageAndTheRailsTakeTheCarsDriveSide() throws Exception {
        String handler = read("app/src/main/java/com/overdrive/app/server/VehicleControlApiHandler.java");
        assertTrue(handler.contains("seats.put(\"rightHandDrive\", com.overdrive.app.byd.DriveSide.rightHandDrive(false));"));
        String source = read("app/src/main/java/com/overdrive/app/rails/host/DaemonVehicleSource.java");
        assertTrue(source.contains("boolean configRhd = !\"lhd\".equalsIgnoreCase(v.optString(\"driveSide\", \"rhd\"));"));
        assertTrue(source.contains(
                "next.rightHandDrive = com.overdrive.app.byd.DriveSide.rightHandDrive(configRhd) ? YES : NO;"));
        // The 3D seat glows sit on the drive side too (+x is the car's left: the left doors are at x 1.0).
        String js = read("app/src/main/assets/web/shared/vehicle-control.js");
        assertFalse(js.contains("var seatPositions"));
        assertTrue(js.contains("var onLeft = this.seatSideOnLeft(pos - 1);"));
        assertTrue(js.contains("lf: { x: 1.0, y: 0.6, z: 0.5 },"));
    }

    @Test
    public void wiring() throws Exception {
        String collector = read("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java");
        assertTrue(collector.contains(
                "return diLink5SeatMemoryWrite(\"resetSeatParamsDriver\", position, confirmation, \"recall\");"));
        assertTrue(collector.contains(
                "return diLink5SeatMemoryWrite(\"saveSeatParamsAllDriver\", position, confirmation, \"save\");"));
        assertFalse(collector.contains("\"saveSeatParamsAll\", position, 1"));
        // No mixed Integer/int ternary left in the memory command.
        String command = between(collector, "private Integer setSeatMemoryCommand(int featureId, int position) {",
                "private boolean diLink5SeatMemoryWrite(");
        assertFalse(command.contains("? BydDeviceHelper.sendSetCommandIntegerResult"));
        assertTrue(command.contains("return Integer.valueOf(BydDeviceHelper.callSetSingle("));
        String read = between(collector, "public int readSeatClimateNow(boolean heat, int area) {",
                "public int readPowerLevelNow() {");
        assertTrue(read.contains("if (area == 2 && isDiLink5Vehicle()) {"));
        assertTrue(read.contains("\"getSeatHeatingNotL1PState\" : \"getSeatVentilatingNotL1PState\""));

        String js = read("app/src/main/assets/web/shared/vehicle-control.js");
        assertTrue(js.contains("self.applySeatDriveSide(seats.rightHandDrive === true);"));
        String css = read("app/src/main/assets/web/shared/vehicle-control.css");
        assertTrue(css.contains("#panelSeats.vc-seats-rhd > #btnSeatHeat1 { -webkit-order: 3; order: 3; }"));
    }

    private static String between(String s, String start, String end) {
        int a = s.indexOf(start);
        assertTrue("missing " + start, a >= 0);
        int b = s.indexOf(end, a + start.length());
        assertTrue("missing " + end, b > a);
        return s.substring(a, b);
    }

    private static String read(String rel) throws Exception {
        Path p = Paths.get(rel);
        if (!Files.exists(p)) p = Paths.get("..").resolve(rel);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}
