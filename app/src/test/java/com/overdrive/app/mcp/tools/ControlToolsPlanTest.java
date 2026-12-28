package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.routing.VehicleCommandRouter;
import com.overdrive.app.mqtt.VehicleControlCatalog;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** What set_climate plans in each car state, and how every tool's request maps onto Home Assistant's catalog. */
public class ControlToolsPlanTest {

    private static final int UNKNOWN = ControlLogic.UNKNOWN;

    @Test
    public void carOnClimateStartIsTheCatalogsModeThenSetpointThenFan() throws Exception {
        ControlLogic.ClimatePlan plan = ControlLogic.planClimate(true, 24, 3, true, 0, false);
        assertEquals(ControlLogic.ClimatePlan.STEPS, plan.kind);
        assertEquals(Arrays.asList("climate/mode=auto", "climate/temperature=24", "climate/fan_mode=3"),
                names(plan.steps));
        assertEquals(ControlLogic.WHAT_CLIMATE_START, plan.powerOnGate);
        assertEquals(Integer.valueOf(24), plan.tempC);
        assertNull(plan.invalid);
    }

    @Test
    public void carOnStartWithoutTemperatureReportsTheCatalogsTwentyTwo() throws Exception {
        ControlLogic.ClimatePlan plan = ControlLogic.planClimate(true, null, null, true, UNKNOWN, false);
        assertEquals(Arrays.asList("climate/mode=auto"), names(plan.steps));
        assertEquals(Integer.valueOf(22), plan.tempC);
        assertEquals(ControlLogic.WHAT_CLIMATE_START, plan.powerOnGate);
    }

    @Test
    public void climateAlreadyOnOnlySendsWhatChanges() throws Exception {
        ControlLogic.ClimatePlan temp = ControlLogic.planClimate(true, 21, null, true, 1, false);
        assertEquals(Arrays.asList("climate/temperature=21"), names(temp.steps));
        assertEquals("a setpoint can switch the car on, so the lock covers it",
                ControlLogic.WHAT_CLIMATE_START, temp.powerOnGate);

        ControlLogic.ClimatePlan fan = ControlLogic.planClimate(true, null, 5, true, 1, false);
        assertEquals(Arrays.asList("climate/fan_mode=5"), names(fan.steps));
        assertNull("the fan never switches the car on", fan.powerOnGate);
        assertNull(fan.tempC);

        ControlLogic.ClimatePlan nothing = ControlLogic.planClimate(true, null, null, true, 1, false);
        assertEquals(ControlLogic.ClimatePlan.ALREADY, nothing.kind);
        assertTrue(nothing.on);
    }

    @Test
    public void switchingOffIsTheCatalogsModeOffInEveryStateAndNeverGated() throws Exception {
        for (boolean awake : new boolean[] {true, false}) {
            ControlLogic.ClimatePlan plan = ControlLogic.planClimate(false, null, null, awake, 1, false);
            assertEquals(Arrays.asList("climate/mode=off"), names(plan.steps));
            assertNull(plan.powerOnGate);
        }
        assertEquals(Arrays.asList("climate/mode=off"),
                names(ControlLogic.planClimate(false, null, null, false, UNKNOWN, false).steps));
        assertEquals("a remote session still running is switched off",
                Arrays.asList("climate/mode=off"),
                names(ControlLogic.planClimate(false, null, null, false, 0, true).steps));
        ControlLogic.ClimatePlan already = ControlLogic.planClimate(false, null, null, true, 0, false);
        assertEquals(ControlLogic.ClimatePlan.ALREADY, already.kind);
        assertFalse(already.on);
        assertNotNull(ControlLogic.planClimate(false, 22, null, true, 1, false).invalid);
        assertNotNull(ControlLogic.planClimate(false, null, 2, true, 1, false).invalid);
    }

    @Test
    public void carOffClimateStartIsTheShortcutsRemoteStartBehindThePowerOnGate() throws Exception {
        ControlLogic.ClimatePlan plan = ControlLogic.planClimate(true, null, null, false, UNKNOWN, false);
        assertEquals(ControlLogic.ClimatePlan.REMOTE_START, plan.kind);
        assertTrue(plan.steps.isEmpty());
        assertEquals(ControlLogic.WHAT_REMOTE_START, plan.powerOnGate);
        assertEquals("starting the climate remotely", plan.powerOnGate);
        JSONObject body = ControlLogic.remoteStartBody(plan);
        assertEquals(22, body.getInt("temp"));
        assertEquals(20, body.getInt("durationMinutes"));
        assertFalse(body.has("fanLevel"));

        JSONObject withFan = ControlLogic.remoteStartBody(ControlLogic.planClimate(true, 19, 4, false, 0, false));
        assertEquals(19, withFan.getInt("temp"));
        assertEquals(4, withFan.getInt("fanLevel"));
        assertEquals(3, withFan.length());
    }

    @Test
    public void carOffRemoteStartTakesSeventeenToThirtyOne() throws Exception {
        assertNull(ControlLogic.planClimate(true, 17, null, false, 0, false).invalid);
        assertNull(ControlLogic.planClimate(true, 31, null, false, 0, false).invalid);
        String invalid = ControlLogic.planClimate(true, 32, null, false, 0, false).invalid;
        assertNotNull(invalid);
        assertTrue(invalid, invalid.contains("17–31 °C"));
        assertNull("the car on takes 32", ControlLogic.planClimate(true, 32, null, true, 0, false).invalid);
    }

    @Test
    public void carOffWithOurRemoteSessionRunningOnlyANewTemperatureRestartsIt() throws Exception {
        ControlLogic.ClimatePlan running = ControlLogic.planClimate(true, null, null, false, UNKNOWN, true);
        assertEquals(ControlLogic.ClimatePlan.REMOTE_RUNNING, running.kind);
        assertNull("nothing is sent, so nothing is gated", running.powerOnGate);
        ControlLogic.ClimatePlan fanOnly = ControlLogic.planClimate(true, null, 4, false, UNKNOWN, true);
        assertEquals("a fan level alone never restarts the session at 22 °C",
                ControlLogic.ClimatePlan.REMOTE_RUNNING, fanOnly.kind);
        assertTrue(fanOnly.steps.isEmpty());
        assertEquals(Integer.valueOf(4), fanOnly.fan);
        assertEquals(ControlLogic.ClimatePlan.REMOTE_START,
                ControlLogic.planClimate(true, 24, null, false, UNKNOWN, true).kind);
        assertEquals(ControlLogic.ClimatePlan.REMOTE_START,
                ControlLogic.planClimate(true, 24, 4, false, UNKNOWN, true).kind);
        assertEquals("switching off still stops it", Arrays.asList("climate/mode=off"),
                names(ControlLogic.planClimate(false, null, null, false, UNKNOWN, true).steps));
    }

    @Test
    public void everyClimateStepIsAValidCatalogCommandAndItsGateMatchesTheRouter() throws Exception {
        List<ControlLogic.Step> steps = new ArrayList<>();
        steps.addAll(ControlLogic.planClimate(true, 24, 3, true, 0, false).steps);
        steps.addAll(ControlLogic.planClimate(true, 32, 7, true, 0, false).steps);
        steps.addAll(ControlLogic.planClimate(true, 17, 1, true, 0, false).steps);
        steps.addAll(ControlLogic.planClimate(false, null, null, true, 1, false).steps);
        for (ControlLogic.Step step : steps) {
            VehicleControlCatalog.ControlAction action = VehicleControlCatalog.get(step.key)
                    .toAction(step.sub, step.payload, null);
            assertNotNull(step.toString(), action);
            assertEquals(step.toString() + ": the gate follows the router's own power-on rule",
                    action.command.wakeVehicleIfOff(), step.canPowerOn);
        }
    }

    @Test
    public void climateStepsBuildTheExpectedRouterCommands() throws Exception {
        VehicleControlCatalog.ControlEntity climate = VehicleControlCatalog.get("climate");
        VehicleCommandRouter.VehicleCommand on = climate.toAction("mode", "auto", null).command;
        assertTrue(on instanceof VehicleCommandRouter.ClimateOnCommand);
        assertEquals(22.0, ((VehicleCommandRouter.ClimateOnCommand) on).tempCelsius, 0.0);
        assertTrue("an occupied car never gets the cloud's OPENAIR", on.localOnlyWhenAwake());

        VehicleCommandRouter.VehicleCommand off = climate.toAction("mode", "off", null).command;
        assertTrue(off instanceof VehicleCommandRouter.ClimateOffCommand);
        assertTrue("an occupied car never gets the cloud's CLOSEAIR", off.localOnlyWhenAwake());

        VehicleCommandRouter.VehicleCommand temp = climate.toAction("temperature", "24", null).command;
        assertEquals(24.0, ((VehicleCommandRouter.ClimateSetTempCommand) temp).tempCelsius, 0.0);
        VehicleCommandRouter.VehicleCommand fan = climate.toAction("fan_mode", "3", null).command;
        assertEquals(3, ((VehicleCommandRouter.ClimateSetFanCommand) fan).level);
    }

    @Test
    public void seatLevelsMapOntoTheCatalogsOffLowHigh() throws Exception {
        assertEquals("off", ControlLogic.seatOption(0));
        assertEquals("low", ControlLogic.seatOption(1));
        assertEquals("high", ControlLogic.seatOption(2));
        assertEquals("high", ControlLogic.seatOption(3));
        assertEquals(Arrays.asList(0, 1, 2, 2), Arrays.asList(ControlLogic.seatCarLevel(0),
                ControlLogic.seatCarLevel(1), ControlLogic.seatCarLevel(2), ControlLogic.seatCarLevel(3)));
        assertEquals("seat_heat_driver", ControlLogic.seatKey(true, "driver"));
        assertEquals("seat_heat_passenger", ControlLogic.seatKey(true, "passenger"));
        assertEquals("seat_vent_driver", ControlLogic.seatKey(false, "driver"));
        assertEquals("seat_vent_passenger", ControlLogic.seatKey(false, "passenger"));
        assertEquals(1, ControlLogic.seatPosition("driver"));
        assertEquals(2, ControlLogic.seatPosition("passenger"));
    }

    @Test
    public void everySeatRequestIsTheCatalogsSeatCommandAtTheCarLevel() throws Exception {
        for (String seat : new String[] {"driver", "passenger"}) {
            for (int level = 0; level <= 3; level++) {
                VehicleControlCatalog.ControlAction heat = VehicleControlCatalog.get(ControlLogic.seatKey(true, seat))
                        .toAction(null, ControlLogic.seatOption(level), null);
                VehicleCommandRouter.SeatHeatCommand h = (VehicleCommandRouter.SeatHeatCommand) heat.command;
                assertEquals(ControlLogic.seatPosition(seat), h.position);
                assertEquals(ControlLogic.seatCarLevel(level), h.level);

                VehicleControlCatalog.ControlAction vent = VehicleControlCatalog.get(ControlLogic.seatKey(false, seat))
                        .toAction(null, ControlLogic.seatOption(level), null);
                VehicleCommandRouter.SeatVentCommand v = (VehicleCommandRouter.SeatVentCommand) vent.command;
                assertEquals(ControlLogic.seatPosition(seat), v.position);
                assertEquals(ControlLogic.seatCarLevel(level), v.level);
            }
        }
    }

    @Test
    public void steeringWheelAndChargeLimitMapOntoTheirCatalogEntities() throws Exception {
        VehicleControlCatalog.ControlEntity wheel = VehicleControlCatalog.get(ControlLogic.KEY_STEERING_HEAT);
        assertTrue(((VehicleCommandRouter.SteeringWheelHeatCommand) wheel.toAction(null, "on", null).command).on);
        assertFalse(((VehicleCommandRouter.SteeringWheelHeatCommand) wheel.toAction(null, "off", null).command).on);

        VehicleControlCatalog.ControlEntity limit = VehicleControlCatalog.get(ControlLogic.KEY_CHARGE_LIMIT);
        for (int percent = 50; percent <= 100; percent++) {
            boolean ours = ControlLogic.chargeLimitProblem(percent, UNKNOWN, UNKNOWN) == null;
            VehicleControlCatalog.ControlAction action = limit.toAction(null, String.valueOf(percent), null);
            assertEquals("percent " + percent + ": the same 5 % steps as Home Assistant", ours, action != null);
            if (action != null) {
                assertEquals(percent, ((VehicleCommandRouter.ChargeCapPercentCommand) action.command).percent);
            }
        }
        VehicleControlCatalog.ControlEntity limitOn = VehicleControlCatalog.get(ControlLogic.KEY_CHARGE_LIMIT_ON);
        assertTrue(((VehicleCommandRouter.ChargeCapToggleCommand) limitOn.toAction(null, "on", null).command).enabled);
    }

    @Test
    public void chargeLimitHonoursTheCarsVerifiedRange() throws Exception {
        assertNull(ControlLogic.chargeLimitProblem(80, UNKNOWN, UNKNOWN));
        assertNull(ControlLogic.chargeLimitProblem(80, 70, 100));
        String below = ControlLogic.chargeLimitProblem(60, 70, 100);
        assertNotNull(below);
        assertTrue(below, below.contains("70–100 %"));
        assertNull("an implausible range is ignored", ControlLogic.chargeLimitProblem(60, 0, 0));
        assertNull(ControlLogic.chargeLimitProblem(60, 120, 90));
    }

    @Test
    public void setpointsReadInFahrenheitAreConvertedAndJunkIsUnknown() throws Exception {
        assertEquals(22, ControlLogic.setpointCelsius(22));
        assertEquals(17, ControlLogic.setpointCelsius(17));
        assertEquals(33, ControlLogic.setpointCelsius(33));
        assertEquals(22, ControlLogic.setpointCelsius(72));
        assertEquals(18, ControlLogic.setpointCelsius(64));
        assertEquals(33, ControlLogic.setpointCelsius(91));
        assertEquals(UNKNOWN, ControlLogic.setpointCelsius(0));
        assertEquals(UNKNOWN, ControlLogic.setpointCelsius(UNKNOWN));
        assertEquals(UNKNOWN, ControlLogic.setpointCelsius(50));
    }

    @Test
    public void readbackConfirmsOnlyWhatTheCarShows() throws Exception {
        ControlLogic.ClimatePlan plan = ControlLogic.planClimate(true, 24, 3, true, 0, false);
        assertTrue(ControlLogic.climateLanded(plan, new ControlLogic.ClimateReadback(1, 24, 22, 3)));
        assertFalse(ControlLogic.climateLanded(plan, new ControlLogic.ClimateReadback(1, 23, 22, 3)));
        assertFalse(ControlLogic.climateLanded(plan, new ControlLogic.ClimateReadback(1, 24, 22, 2)));
        assertFalse(ControlLogic.climateLanded(plan, new ControlLogic.ClimateReadback(0, 24, 22, 3)));
        assertFalse(ControlLogic.climateLanded(plan, ControlLogic.ClimateReadback.none()));
        ControlLogic.ClimatePlan off = ControlLogic.planClimate(false, null, null, true, 1, false);
        assertTrue(ControlLogic.climateLanded(off, new ControlLogic.ClimateReadback(0, UNKNOWN, UNKNOWN, UNKNOWN)));
        assertFalse(ControlLogic.climateLanded(off, ControlLogic.ClimateReadback.none()));
    }

    private static List<String> names(List<ControlLogic.Step> steps) {
        List<String> out = new ArrayList<>();
        for (ControlLogic.Step s : steps) out.add(s.toString());
        return out;
    }
}
