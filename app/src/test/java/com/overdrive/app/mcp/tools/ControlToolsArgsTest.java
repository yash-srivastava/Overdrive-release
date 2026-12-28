package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.mcp.McpArgs;

import org.json.JSONObject;
import org.junit.Test;

/** Argument checks of every control tool: everything that runs before the car is asked anything. */
public class ControlToolsArgsTest {

    @Test
    public void climateTakesOnWithOptionalWholeDegreeTemperatureAndFan() throws Exception {
        ControlTools.ClimateArgs a = ControlTools.climateArgs(obj("on", true, "temperature_c", 24, "fan_level", 3));
        assertTrue(a.on);
        assertEquals(Integer.valueOf(24), a.tempC);
        assertEquals(Integer.valueOf(3), a.fan);

        ControlTools.ClimateArgs off = ControlTools.climateArgs(obj("on", false));
        assertFalse(off.on);
        assertNull(off.tempC);
        assertNull(off.fan);

        ControlTools.ClimateArgs nulls = ControlTools.climateArgs(
                obj("on", true, "temperature_c", JSONObject.NULL, "fan_level", JSONObject.NULL));
        assertNull(nulls.tempC);
        assertNull(nulls.fan);
        assertEquals(Integer.valueOf(22), ControlTools.climateArgs(obj("on", true, "temperature_c", 22.0)).tempC);
    }

    @Test
    public void climateRefusesBadArguments() throws Exception {
        invalid(() -> ControlTools.climateArgs(obj()));
        invalid(() -> ControlTools.climateArgs(obj("on", "true")));
        invalid(() -> ControlTools.climateArgs(obj("on", 1)));
        invalid(() -> ControlTools.climateArgs(obj("on", true, "temperature_c", 21.5)));
        invalid(() -> ControlTools.climateArgs(obj("on", true, "temperature_c", 16)));
        invalid(() -> ControlTools.climateArgs(obj("on", true, "temperature_c", 33)));
        invalid(() -> ControlTools.climateArgs(obj("on", true, "temperature_c", "22")));
        invalid(() -> ControlTools.climateArgs(obj("on", true, "fan_level", 0)));
        invalid(() -> ControlTools.climateArgs(obj("on", true, "fan_level", 8)));
        invalid(() -> ControlTools.climateArgs(obj("on", true, "mode", "auto")));
    }

    @Test
    public void chargeLimitTakesFivePercentSteps() throws Exception {
        assertEquals(80, ControlTools.chargeArgs(obj("percent", 80)));
        assertEquals(50, ControlTools.chargeArgs(obj("percent", 50)));
        assertEquals(100, ControlTools.chargeArgs(obj("percent", 100)));
        McpArgs.Invalid step = invalid(() -> ControlTools.chargeArgs(obj("percent", 82)));
        assertTrue(step.getMessage(), step.getMessage().contains("multiple of 5"));
        invalid(() -> ControlTools.chargeArgs(obj("percent", 45)));
        invalid(() -> ControlTools.chargeArgs(obj("percent", 105)));
        invalid(() -> ControlTools.chargeArgs(obj("percent", "80")));
        invalid(() -> ControlTools.chargeArgs(obj("percent", 80.5)));
        invalid(() -> ControlTools.chargeArgs(obj()));
        invalid(() -> ControlTools.chargeArgs(obj("percent", 80, "enabled", true)));
    }

    @Test
    public void seatsTakeDriverOrPassengerAndLevelsZeroToThree() throws Exception {
        ControlTools.SeatArgs a = ControlTools.seatArgs(obj("seat", "driver", "level", 3));
        assertEquals("driver", a.seat);
        assertEquals(3, a.level);
        assertEquals("passenger", ControlTools.seatArgs(obj("seat", "Passenger", "level", 0)).seat);
        invalid(() -> ControlTools.seatArgs(obj("seat", "rear", "level", 1)));
        invalid(() -> ControlTools.seatArgs(obj("seat", "driver", "level", 4)));
        invalid(() -> ControlTools.seatArgs(obj("seat", "driver", "level", -1)));
        invalid(() -> ControlTools.seatArgs(obj("seat", "driver", "level", 1.5)));
        invalid(() -> ControlTools.seatArgs(obj("seat", "driver")));
        invalid(() -> ControlTools.seatArgs(obj("level", 1)));
        invalid(() -> ControlTools.seatArgs(obj("seat", "driver", "level", 1, "zone", 2)));
    }

    @Test
    public void steeringAndSentryTakeOneStrictBoolean() throws Exception {
        assertTrue(ControlTools.onArg(obj("on", true), "on"));
        assertFalse(ControlTools.onArg(obj("armed", false), "armed"));
        invalid(() -> ControlTools.onArg(obj("on", "on"), "on"));
        invalid(() -> ControlTools.onArg(obj(), "on"));
        invalid(() -> ControlTools.onArg(obj("on", true), "armed"));
        invalid(() -> ControlTools.onArg(obj("armed", true, "mode", "full"), "armed"));
    }

    @Test
    public void automationTakesExactlyOneOfIdOrName() throws Exception {
        ControlTools.AutomationArgs byName = ControlTools.automationArgs(obj("name", "  Morning warm-up "));
        assertEquals("Morning warm-up", byName.name);
        assertNull(byName.id);
        ControlTools.AutomationArgs byId = ControlTools.automationArgs(obj("automation_id", "a1b2-c3_d4.e5"));
        assertEquals("a1b2-c3_d4.e5", byId.id);
        assertNull(byId.name);

        invalid(() -> ControlTools.automationArgs(obj()));
        invalid(() -> ControlTools.automationArgs(obj("name", "   ")));
        invalid(() -> ControlTools.automationArgs(obj("name", "Morning", "automation_id", "a1")));
        McpArgs.Invalid unsafe = invalid(() -> ControlTools.automationArgs(obj("automation_id", "a b")));
        assertTrue(unsafe.getMessage(), unsafe.getMessage().contains("name instead"));
        invalid(() -> ControlTools.automationArgs(obj("automation_id", "../debug")));
        invalid(() -> ControlTools.automationArgs(obj("automation_id", "..")));
        invalid(() -> ControlTools.automationArgs(obj("automation_id", "x/y")));
        invalid(() -> ControlTools.automationArgs(obj("name", "line\nbreak")));
        invalid(() -> ControlTools.automationArgs(obj("name", repeat('n', 121))));
        invalid(() -> ControlTools.automationArgs(obj("name", 7)));
        invalid(() -> ControlTools.automationArgs(obj("name", "Morning", "force", true)));
    }

    private static McpArgs.Invalid invalid(org.junit.function.ThrowingRunnable call) {
        return assertThrows(McpArgs.Invalid.class, call);
    }

    private static JSONObject obj(Object... kv) throws Exception {
        JSONObject o = new JSONObject();
        for (int i = 0; i < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
        return o;
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(c);
        return sb.toString();
    }
}
