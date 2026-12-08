package com.overdrive.app.automation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.condition.BydEvent;

import org.json.JSONObject;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Feature-owned automations: in force in the engine, hidden from every owner surface and refused by every id-based
 * owner edit, left alone by the owner's bulk replace, saved for the next daemon start, gone on clear, and the hidden
 * featureEvent action speaks only for the feature that owns the automation.
 */
public class FeatureAutomationsTest {
    private static final String A = "test-a";
    private static final String B = "test-b";
    private static Path dir;

    @BeforeClass
    public static void harness() throws Exception {
        com.overdrive.app.logging.DaemonLogger.Config config = new com.overdrive.app.logging.DaemonLogger.Config();
        config.enableConsoleLog = false;
        config.enableFileLog = false;
        config.enableStdoutLog = true;
        com.overdrive.app.logging.DaemonLogger.configure(config);
        dir = Files.createTempDirectory("overdrive-feature-automations");
        FeatureAutomations.setDirForTest(dir.toFile());
    }

    @After
    public void cleanUp() {
        FeatureAutomations.clear(A);
        FeatureAutomations.clear(B);
        FeatureAutomations.setCallback(A, null);
        Automations.deleteAutomation("owner-feature-test-1");
        Automations.deleteAutomation("owner-feature-test-2");
    }

    @AfterClass
    public static void dropDir() throws Exception {
        FeatureAutomations.setDirForTest(null);
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
        }
    }

    /** A rule firing on a gear change that tells its feature {@code event}. */
    private static JSONObject rule(String event) throws Exception {
        return new JSONObject("{\"triggers\":[{\"type\":\"gear\"}],\"conditions\":[],"
                + "\"actions\":[{\"type\":\"featureEvent\",\"variables\":{\"event\":\"" + event + "\"}}]}");
    }

    private static String rules(String... keys) throws Exception {
        JSONObject o = new JSONObject();
        for (String k : keys) o.put(k, rule(k + "-fired"));
        return o.toString();
    }

    @Test
    public void theyRunInTheEngineButTheOwnerNeverSeesThem() throws Exception {
        assertTrue(FeatureAutomations.put(A, rules("speeding", "door")));
        assertEquals(List.of("door", "speeding"), FeatureAutomations.keys(A));
        assertTrue("their signals are polled", Automations.isEventReferenced(BydEvent.GEAR));

        String id = FeatureAutomations.ID_PREFIX + A + ":speeding";
        assertFalse(Automations.toJson().has(id));
        assertFalse(Automations.toJson().toString().contains("speeding-fired"));
        assertFalse(Automations.listForPicker(null).toString().contains(id));
        assertFalse(Automations.listForShortcuts().toString().contains(id));
        assertFalse(Automations.diagnosticContext("").toString().contains(id));
        assertFalse(Automations.exists(id));
        assertFalse(Automations.automationExists(id));
        assertNull(Automations.primaryActionsOf(id));

        // Every id-based owner edit, run or delete refuses them.
        assertFalse(Automations.updateAutomation(id, rule("hijack")));
        assertFalse(Automations.updateAutomation(id, Automation.fromJson(rule("hijack"))));
        assertFalse(Automations.deleteAutomation(id));
        assertFalse(Automations.disableAutomation(id, true));
        assertFalse(Automations.setAutomationMode(id, Automation.MODE_MANUAL));
        assertFalse(Automations.toggleAutomation(id));
        assertFalse(Automations.triggerExplicitActions(id, false));
        assertEquals(List.of("door", "speeding"), FeatureAutomations.keys(A));
    }

    @Test
    public void putReplacesTheOwnersWholeSetAndOnlyItsOwn() throws Exception {
        assertTrue(FeatureAutomations.put(A, rules("one", "two")));
        assertTrue(FeatureAutomations.put(B, rules("other")));
        assertTrue(FeatureAutomations.put(A, rules("three")));
        assertEquals(List.of("three"), FeatureAutomations.keys(A));
        assertEquals(List.of("other"), FeatureAutomations.keys(B));
    }

    @Test
    public void anInvalidSetChangesNothing() throws Exception {
        assertTrue(FeatureAutomations.put(A, rules("kept")));
        JSONObject bad = new JSONObject(rules("fine"));
        bad.put("broken", new JSONObject("{\"triggers\":[{\"type\":\"noSuchSignal\"}],\"actions\":[]}"));
        assertFalse(FeatureAutomations.put(A, bad.toString()));
        assertFalse(FeatureAutomations.put(A, new JSONObject().put("bad key!", rule("x")).toString()));
        assertFalse(FeatureAutomations.put(A, "not json"));
        assertFalse(FeatureAutomations.put(A, null));
        assertFalse(FeatureAutomations.put("Not An Owner", rules("x")));
        assertFalse(FeatureAutomations.put("", rules("x")));
        JSONObject tooMany = new JSONObject();
        for (int i = 0; i <= FeatureAutomations.MAX_PER_OWNER; i++) tooMany.put("r" + i, rule("e"));
        assertFalse(FeatureAutomations.put(A, tooMany.toString()));
        assertEquals(List.of("kept"), FeatureAutomations.keys(A));
    }

    @Test
    public void theySurviveARestart() throws Exception {
        assertTrue(FeatureAutomations.put(B, rules("trip")));
        assertTrue(new File(dir.toFile(), "feature-" + B + ".json").isFile());
        // A daemon restart: the engine starts empty and its startup loads the saved files.
        Automations.replaceFeatureAutomations(B, Collections.emptyMap());
        assertTrue(FeatureAutomations.keys(B).isEmpty());
        FeatureAutomations.loadAll();
        assertEquals(List.of("trip"), FeatureAutomations.keys(B));
        assertTrue(Automations.isEventReferenced(BydEvent.GEAR));

        // A torn live file falls back to the last good copy.
        assertTrue(FeatureAutomations.put(B, rules("trip", "alert")));
        Files.write(dir.resolve("feature-" + B + ".json"), "{torn".getBytes(StandardCharsets.UTF_8));
        Automations.replaceFeatureAutomations(B, Collections.emptyMap());
        FeatureAutomations.loadAll();
        assertEquals(List.of("trip"), FeatureAutomations.keys(B));
    }

    @Test
    public void clearRemovesThemFromTheEngineAndFromDisk() throws Exception {
        assertTrue(FeatureAutomations.put(A, rules("gone")));
        FeatureAutomations.clear(A);
        assertTrue(FeatureAutomations.keys(A).isEmpty());
        assertFalse(new File(dir.toFile(), "feature-" + A + ".json").exists());
        FeatureAutomations.loadAll();
        assertTrue(FeatureAutomations.keys(A).isEmpty());
    }

    @Test
    public void theOwnersBulkReplaceLeavesThemAlone() throws Exception {
        assertTrue(FeatureAutomations.put(A, rules("guard")));
        JSONObject backup = new JSONObject().put("owner-feature-test-1", rule("owner"));
        assertEquals(1, Automations.importAutomations(backup, true));
        assertEquals(List.of("guard"), FeatureAutomations.keys(A));
        // And a backup can't bring in a feature's id.
        JSONObject forged = new JSONObject().put(FeatureAutomations.ID_PREFIX + A + ":forged", rule("x"));
        assertEquals(0, Automations.importAutomations(forged, false));
        assertEquals(List.of("guard"), FeatureAutomations.keys(A));
    }

    @Test
    public void featureEventSpeaksOnlyForTheFeatureThatOwnsTheAutomation() throws Exception {
        List<String> heard = new ArrayList<>();
        FeatureAutomations.setCallback(A, (key, event) -> heard.add(key + " " + event));
        assertTrue(FeatureAutomations.put(A, rules("door")));
        assertTrue(Automations.triggerActions(FeatureAutomations.ID_PREFIX + A + ":door", false));
        assertEquals(List.of("door door-fired"), heard);

        // The owner's own automation with the (hidden) action: refused, nothing heard.
        assertTrue(Automations.updateAutomation("owner-feature-test-2", rule("spoofed")));
        assertTrue(Automations.triggerActions("owner-feature-test-2", false));
        assertEquals(List.of("door door-fired"), heard);
        FeatureAutomations.fire(null, "spoofed");
        assertEquals(1, heard.size());
    }

    @Test
    public void theActionIsNotInTheOwnersCatalog() {
        String schema = Automations.schemaJson().toString();
        assertFalse(schema.contains("\"featureEvent\""));
        assertTrue(Automations.getAction("featureEvent") != null);
    }
}
