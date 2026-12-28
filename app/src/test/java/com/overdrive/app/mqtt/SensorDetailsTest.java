package com.overdrive.app.mqtt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.json.JSONObject;
import org.junit.Test;

public class SensorDetailsTest {

    private static JSONObject announced(String... keys) throws Exception {
        JSONObject snapshot = new JSONObject();
        for (String key : keys) snapshot.put(key, 1);
        return new JSONObject(HomeAssistantDiscovery.buildBundle(
                "device", null, null, null, "base", snapshot, null, false)).getJSONObject("cmps");
    }

    @Test
    public void voltagesAndUnclassedReadingsSayHowManyDecimalsToShow() throws Exception {
        JSONObject c = announced("cell_v_max", "volt_12v", "slope_deg", "speed", "gear");
        assertEquals(3, c.getJSONObject("cell_v_max").getInt("suggested_display_precision"));
        assertEquals(1, c.getJSONObject("volt_12v").getInt("suggested_display_precision"));
        assertEquals(1, c.getJSONObject("slope_deg").getInt("suggested_display_precision"));
        assertFalse(c.getJSONObject("speed").has("suggested_display_precision"));
        assertFalse(c.getJSONObject("gear").has("suggested_display_precision"));
    }

    @Test
    public void renamedAndNewlyNamedSensorsKeepTheirIds() throws Exception {
        JSONObject c = announced("capacity", "tyre_leak_fl", "climate_setpoint");
        assertEquals("Battery Energy Remaining", c.getJSONObject("capacity").getString("name"));
        assertEquals("Tyre Leak FL", c.getJSONObject("tyre_leak_fl").getString("name"));
        assertEquals("°C", c.getJSONObject("climate_setpoint").getString("unit_of_measurement"));
        String id = c.getJSONObject("capacity").getString("unique_id");
        assertEquals("_capacity", id.substring(id.length() - "_capacity".length()));
    }

    @Test
    public void aSettingThatIsOnIsNotAProblem() throws Exception {
        assertFalse(announced("speed_limit_warning").getJSONObject("speed_limit_warning").has("device_class"));
    }

    @Test
    public void onlySentryArmedGoesUnavailableWithTheCar() throws Exception {
        JSONObject c = announced("sentry_armed", "sentry_enabled", "soc");
        assertEquals("base/availability", c.getJSONObject("sentry_armed")
                .getJSONArray("availability").getJSONObject(0).getString("topic"));
        assertFalse(c.getJSONObject("sentry_enabled").has("availability"));
        assertFalse(c.getJSONObject("soc").has("availability"));
    }

    @Test
    public void statesOutsideTheOfferedOptionsAreUnknown() {
        JSONObject climate = VehicleControlCatalog.get("climate").component("base", "node");
        assertEquals("{{ value if value | int(0) > 0 else 'None' }}",
                climate.optString("fan_mode_state_template"));
        assertEquals("C", climate.optString("temperature_unit"));
        JSONObject engine = VehicleControlCatalog.get("hold_battery").component("base", "node");
        assertFalse(engine.optString("value_template").contains("'off'"));
    }
}
