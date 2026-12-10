package com.overdrive.app.automation.condition;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.Automations;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** The daemon's Bluetooth read exists only while an enabled rule reads btState or btDeviceName. */
public class BluetoothEventPollTest {
    private final List<String> ids = new ArrayList<>();

    @BeforeClass
    public static void configureHarness() throws Exception {
        // Only takes effect if no earlier test in this JVM loaded Automations; harmless otherwise.
        System.setProperty("overdrive.automation.home",
                java.nio.file.Files.createTempDirectory("overdrive-bt-poll").toString());
        com.overdrive.app.logging.DaemonLogger.Config config =
                new com.overdrive.app.logging.DaemonLogger.Config();
        config.enableConsoleLog = false;
        config.enableFileLog = false;
        config.enableStdoutLog = true;
        com.overdrive.app.logging.DaemonLogger.configure(config);
    }

    @After
    public void cleanup() {
        for (String id : ids) Automations.deleteAutomation(id);
        ids.clear();
    }

    @Test
    public void aBtStateTriggerStartsThePollAndRemovingTheRuleStopsIt() throws Exception {
        assertFalse(BluetoothEvent.isScheduledForTest());
        String id = save(rule(trigger("btState"), new JSONArray(), false));
        assertTrue(BluetoothEvent.isScheduledForTest());
        Automations.deleteAutomation(id);
        assertFalse(BluetoothEvent.isScheduledForTest());
    }

    @Test
    public void aDeviceNameConditionAloneStartsIt() throws Exception {
        save(rule(trigger("callState"), new JSONArray().put(trigger("btDeviceName")
                .put("comparator", "eq").put("value", "Pixel 8")), false));
        assertTrue(BluetoothEvent.isScheduledForTest());
    }

    @Test
    public void disabledOrUnrelatedRulesDoNotStartIt() throws Exception {
        save(rule(trigger("btState"), new JSONArray(), true));
        save(rule(trigger("callState"), new JSONArray(), false));
        assertFalse(BluetoothEvent.isScheduledForTest());
    }

    private String save(JSONObject rule) {
        String id = "bt-poll-" + UUID.randomUUID();
        assertTrue(Automations.updateAutomation(id, rule));
        ids.add(id);
        return id;
    }

    private static JSONObject trigger(String type) throws Exception {
        return new JSONObject().put("type", type).put("variables", new JSONObject());
    }

    private static JSONObject rule(JSONObject trigger, JSONArray conditions, boolean disabled)
            throws Exception {
        return new JSONObject()
                .put("triggers", new JSONArray().put(trigger))
                .put("conditions", conditions)
                .put("delay", 0)
                .put("actions", new JSONArray().put(new JSONObject()
                        .put("type", "setVariable")
                        .put("variables", new JSONObject()
                                .put("name", "bt_poll_probe")
                                .put("value", "x"))))
                .put("name", "Bluetooth poll probe")
                .put("disabled", disabled);
    }
}
