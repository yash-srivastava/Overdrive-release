package com.overdrive.app.automation.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.automation.AutomationCategories;
import com.overdrive.app.automation.type.Type;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

/** Issue #1482: automations can set the front vent mode (swing on/off) per side. */
public class VentModeAutomationActionTest {

    @Test
    public void ventModeActionTakesSideAndMode() throws Exception {
        Action action = new Actions().getAction("ventMode");
        assertTrue(action instanceof ApiAction);
        List<Type> variables = ((ApiAction) action).getVariables();
        assertEquals(2, variables.size());
        assertEquals("side", variables.get(0).getLabel().getId());
        assertEquals("mode", variables.get(1).getLabel().getId());
        assertEquals(AutomationCategories.CLIMATE, AutomationCategories.forId("ventMode"));

        AutomationAction driverSwingOff = action.fromJson(new JSONObject().put("variables",
                new JSONObject().put("side", "driver").put("mode", "free")));
        assertNotNull(driverSwingOff);
        assertEquals("driver", driverSwingOff.getVariables().get("side"));
        assertEquals("free", driverSwingOff.getVariables().get("mode"));

        assertNull(action.fromJson(new JSONObject().put("variables",
                new JSONObject().put("side", "rear").put("mode", "swing"))));
        assertNull(action.fromJson(new JSONObject().put("variables",
                new JSONObject().put("side", "driver").put("mode", "wiggle"))));
    }

    @Test
    public void bodyMatchesTheClimateVentModeCommand() throws Exception {
        String actions = read("app/src/main/java/com/overdrive/app/automation/action/Actions.java");
        assertTrue(actions.contains(
                "\"{\\\"action\\\":\\\"vent_mode\\\",\\\"side\\\":\\\"${side}\\\",\\\"mode\\\":\\\"${mode}\\\"}\""));
        String handler = read("app/src/main/java/com/overdrive/app/server/VehicleControlApiHandler.java");
        assertTrue(handler.contains("case \"vent_mode\": {"));
    }

    @Test
    public void englishLabelsExist() throws Exception {
        JSONObject server = new JSONObject(read("app/src/main/assets/server-i18n/en.json"))
                .getJSONObject("automation");
        for (String key : new String[] {"set_vent_mode", "set_vent_mode_description", "vent_mode",
                "vent_mode_swing", "vent_mode_free", "vent_mode_focus", "vent_mode_avoid",
                "vent_mode_off", "driver", "passenger", "area"}) {
            assertTrue("Missing automation." + key, server.has(key));
        }
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
