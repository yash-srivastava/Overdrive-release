package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.server.VehicleControlApiHandlerSeatSideAccess;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** #1844: Sealion 7 (DiLink 5, RHD) seat memory, seat climate readback, and seat sides. */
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
    public void onlyTheCarsOwnSettingMovesTheDriverRight() {
        assertTrue(VehicleControlApiHandlerSeatSideAccess.rhd("1"));
        assertTrue(VehicleControlApiHandlerSeatSideAccess.rhd(" 1 "));
        assertFalse(VehicleControlApiHandlerSeatSideAccess.rhd("0"));
        assertFalse(VehicleControlApiHandlerSeatSideAccess.rhd(""));
        assertFalse(VehicleControlApiHandlerSeatSideAccess.rhd(null));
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
