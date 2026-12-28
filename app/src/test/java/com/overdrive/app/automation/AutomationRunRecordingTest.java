package com.overdrive.app.automation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.action.SetVariableAction;
import com.overdrive.app.automation.value.Value;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** Runs through the real engine land in the run history with what started them and why they failed. */
public class AutomationRunRecordingTest {

    @BeforeClass
    public static void harness() throws Exception {
        System.setProperty(Automations.AUTOMATION_HOME_PROPERTY,
                Files.createTempDirectory("overdrive-run-history").toString());
        com.overdrive.app.logging.DaemonLogger.Config config =
                new com.overdrive.app.logging.DaemonLogger.Config();
        config.enableConsoleLog = false;
        config.enableFileLog = false;
        config.enableStdoutLog = true;
        com.overdrive.app.logging.DaemonLogger.configure(config);
    }

    private final String suffix = Long.toHexString(System.nanoTime());
    private final List<String> ids = new ArrayList<>();

    @After
    public void cleanup() {
        for (String id : ids) Automations.deleteAutomation(id);
    }

    @Test
    public void runNowRecordsTheFailedActionWithItsReasonAndKeepsGoing() throws Exception {
        String id = "run-history-test-" + suffix;
        String out = "run_history_out_" + suffix;
        JSONArray actions = new JSONArray()
                // A system package is refused before anything is sent: a pure-JVM failure.
                .put(new JSONObject().put("type", "appCommand").put("variables", new JSONObject()
                        .put("package", "com.android.settings")
                        .put("action", "com.android.settings.PROBE_" + suffix)))
                .put(setVariable(out, "after"));
        save(id, manual(actions));

        assertTrue(Automations.triggerExplicitActions(id, false));

        JSONObject entry = AutomationRunHistory.get().history(id, 1).getJSONObject(0);
        assertEquals("test", entry.getString("source"));
        assertEquals("failed", entry.getString("status"));
        assertEquals("appCommand", entry.getString("failedAction"));
        assertEquals("refused", entry.getString("reason"));
        JSONArray steps = entry.getJSONArray("steps");
        assertEquals(2, steps.length());
        assertEquals("appCommand", steps.getJSONObject(0).getString("type"));
        assertEquals("failed", steps.getJSONObject(0).getString("status"));
        assertEquals("refused", steps.getJSONObject(0).getString("reason"));
        assertEquals("ok", steps.getJSONObject(1).getString("status"));
        assertEquals("after", variable(out));
        // The action's own text names the package and the action: neither is kept.
        assertFalse(entry.toString(), entry.toString().contains("settings"));
        assertFalse(entry.toString(), entry.toString().contains(suffix));
    }

    @Test
    public void aTimedOutWaitStopsTheRunAndTheRestIsSkipped() throws Exception {
        String id = "run-history-wait-" + suffix;
        String out = "run_history_wait_out_" + suffix;
        JSONArray actions = new JSONArray()
                .put(new JSONObject().put("type", "waitUntilState").put("variables", new JSONObject()
                        .put("event", "variable:name=run_history_never_" + suffix)
                        .put("state", "yes")
                        .put("timeout", 1)))
                .put(setVariable(out, "after"));
        save(id, manual(actions));

        assertTrue(Automations.triggerExplicitActions(id, true));

        JSONObject entry = AutomationRunHistory.get().history(id, 1).getJSONObject(0);
        assertEquals("manual", entry.getString("source"));
        assertEquals("aborted", entry.getString("status"));
        assertEquals("waitUntilState", entry.getString("failedAction"));
        assertEquals("timed_out", entry.getString("reason"));
        JSONArray steps = entry.getJSONArray("steps");
        assertEquals("aborted", steps.getJSONObject(0).getString("status"));
        assertEquals("skipped", steps.getJSONObject(1).getString("status"));
        // Saving seeded the variable empty; the skipped step never set it.
        assertFalse("after".equals(variable(out)));
    }

    @Test
    public void triggeredRunsNameTheirTriggerAndUnmetConditionsCoalesce() throws Exception {
        String id = "run-history-auto-" + suffix;
        String trigger = "run_history_trigger_" + suffix;
        String gate = "run_history_gate_" + suffix;
        String out = "run_history_auto_out_" + suffix;
        Automations.update(SetVariableAction.variableEvent(gate), "closed", true);
        Automations.update(SetVariableAction.variableEvent(trigger), "0", true);
        JSONObject json = new JSONObject()
                .put("triggers", new JSONArray().put(new JSONObject().put("type", "variable")
                        .put("variables", new JSONObject().put("name", trigger))))
                .put("conditions", new JSONArray().put(new JSONObject().put("type", "variable")
                        .put("variables", new JSONObject().put("name", gate))
                        .put("comparator", "eq")
                        .put("value", "open")))
                .put("delay", 0)
                .put("actions", new JSONArray().put(setVariable(out, "fired")))
                .put("name", "run history trigger probe")
                .put("disabled", false);
        save(id, json);

        Automations.updateObservedEdge(SetVariableAction.variableEvent(trigger), "1");
        Automations.updateObservedEdge(SetVariableAction.variableEvent(trigger), "2");
        JSONArray entries = AutomationRunHistory.get().history(id, 20);
        assertEquals(entries.toString(), 1, entries.length());
        assertEquals("conditions_not_met", entries.getJSONObject(0).getString("status"));
        assertEquals("variable", entries.getJSONObject(0).getString("trigger"));
        assertEquals(2, entries.getJSONObject(0).getInt("count"));

        Automations.update(SetVariableAction.variableEvent(gate), "open", true);
        Automations.updateObservedEdge(SetVariableAction.variableEvent(trigger), "3");
        assertEquals("fired", awaitVariable(out, "fired", 5000));
        JSONObject run = awaitFinished(id, 5000);
        assertEquals("completed", run.getString("status"));
        assertEquals("trigger", run.getString("source"));
        assertEquals("variable", run.getString("trigger"));
        assertEquals("ok", run.getJSONArray("steps").getJSONObject(0).getString("status"));
        entries = AutomationRunHistory.get().history(id, 20);
        assertEquals(2, entries.length());
        assertEquals(2, entries.getJSONObject(1).getInt("count"));

        // Deleting the automation drops its history.
        assertTrue(Automations.deleteAutomation(id));
        ids.remove(id);
        assertEquals(0, AutomationRunHistory.get().history(id, 20).length());
    }

    @Test
    public void runNowOfADisabledAutomationIsRecordedAsSkipped() throws Exception {
        String id = "run-history-off-" + suffix;
        JSONObject json = manual(new JSONArray().put(setVariable("run_history_off_" + suffix, "x")));
        json.remove("manualOnly");
        save(id, json);

        assertTrue(Automations.triggerExplicitActions(id, false));
        assertTrue(Automations.triggerExplicitActions(id, false));

        JSONObject entry = AutomationRunHistory.get().history(id, 1).getJSONObject(0);
        assertEquals("skipped", entry.getString("status"));
        assertEquals("test", entry.getString("source"));
        assertEquals("disabled", entry.getString("reason"));
        assertEquals(2, entry.getInt("count"));
    }

    private void save(String id, JSONObject json) {
        assertTrue(Automations.updateAutomation(id, json));
        ids.add(id);
    }

    private JSONObject manual(JSONArray actions) throws Exception {
        return new JSONObject()
                .put("triggers", new JSONArray().put(new JSONObject().put("type", "variable")
                        .put("variables", new JSONObject().put("name", "run_history_idle_" + suffix))))
                .put("conditions", new JSONArray())
                .put("delay", 0)
                .put("actions", actions)
                .put("name", "run history probe")
                .put("disabled", true)
                .put("manualOnly", true);
    }

    private static JSONObject setVariable(String name, String value) throws Exception {
        return new JSONObject().put("type", "setVariable")
                .put("variables", new JSONObject().put("name", name).put("value", value));
    }

    private static String variable(String name) {
        Value value = Automations.getStateValue(SetVariableAction.variableEvent(name));
        return value == null ? null : value.toString();
    }

    private static String awaitVariable(String name, String expected, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (expected.equals(variable(name))) return expected;
            Thread.sleep(25L);
        }
        return variable(name);
    }

    private static JSONObject awaitFinished(String id, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            JSONArray entries = AutomationRunHistory.get().history(id, 1);
            JSONObject newest = entries.length() == 0 ? null : entries.getJSONObject(0);
            if (newest != null && newest.optBoolean("run") && !"running".equals(newest.optString("status"))
                    && !"deferred".equals(newest.optString("status"))) {
                return newest;
            }
            if (System.currentTimeMillis() >= deadline) return newest == null ? new JSONObject() : newest;
            Thread.sleep(25L);
        }
    }
}
