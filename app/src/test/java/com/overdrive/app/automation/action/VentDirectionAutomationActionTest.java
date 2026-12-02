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

import java.util.List;

/** #1482 follow-up: automations can point one front vent (the vent_direction command). */
public class VentDirectionAutomationActionTest {

    @Test
    public void ventDirectionTakesVentAndBothAngles() throws Exception {
        Action action = new Actions().getAction("ventDirection");
        assertTrue(action instanceof ApiAction);
        List<Type> vars = ((ApiAction) action).getVariables();
        assertEquals(3, vars.size());
        assertEquals("vent", vars.get(0).getLabel().getId());
        assertEquals("h", vars.get(1).getLabel().getId());
        assertEquals("v", vars.get(2).getLabel().getId());
        assertEquals(AutomationCategories.CLIMATE, AutomationCategories.forId("ventDirection"));

        AutomationAction ok = action.fromJson(new JSONObject().put("variables",
                new JSONObject().put("vent", "passenger_right").put("h", 15).put("v", -20)));
        assertNotNull(ok);
        assertNull(action.fromJson(new JSONObject().put("variables",
                new JSONObject().put("vent", "rear").put("h", 0).put("v", 0))));
        assertNull(action.fromJson(new JSONObject().put("variables",
                new JSONObject().put("vent", "driver_left").put("h", 90).put("v", 0))));
    }
}
