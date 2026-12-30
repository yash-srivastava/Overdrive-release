package com.overdrive.app.automation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The per-automation run history: caps, coalescing, persistence, privacy and deletion. */
public class AutomationRunHistoryTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private final List<Runnable> scheduled = new ArrayList<>();

    @BeforeClass
    public static void quietLogs() {
        com.overdrive.app.logging.DaemonLogger.Config config =
                new com.overdrive.app.logging.DaemonLogger.Config();
        config.enableConsoleLog = false;
        config.enableFileLog = false;
        config.enableStdoutLog = true;
        com.overdrive.app.logging.DaemonLogger.configure(config);
    }

    private File file() {
        return new File(folder.getRoot(), AutomationRunHistory.FILE_NAME);
    }

    private AutomationRunHistory store() {
        return new AutomationRunHistory(file(), (task, delayMs) -> scheduled.add(task), null);
    }

    private static AutomationAction action(String type) {
        return new AutomationAction(type, new HashMap<>());
    }

    private static String[] note(String code, String message) {
        return new String[] {code, message};
    }

    @Test
    public void keepsTheNewestTwentyRunsPerAutomation() throws Exception {
        AutomationRunHistory history = store();
        for (int i = 0; i < 25; i++) {
            AutomationRunHistory.Run run = history.beginRun("rule", AutomationRunHistory.SOURCE_TRIGGER,
                    "trigger" + i, false, Collections.singletonList(action("notification")));
            run.finish(AutomationRunHistory.COMPLETED);
        }
        history.beginRun("other", AutomationRunHistory.SOURCE_TEST, null, false, Collections.emptyList())
                .finish(AutomationRunHistory.COMPLETED);

        JSONArray entries = history.history("rule", 100);
        assertEquals(AutomationRunHistory.MAX_ENTRIES, entries.length());
        assertEquals("trigger24", entries.getJSONObject(0).getString("trigger"));
        assertEquals("trigger5", entries.getJSONObject(19).getString("trigger"));
        assertEquals(1, history.history("other", 20).length());
        assertEquals(3, history.history("rule", 3).length());
        assertEquals(1, history.history("rule", 0).length());
        assertEquals(0, history.history("unknown", 20).length());
    }

    @Test
    public void keepsAtMostOneHundredAutomations() throws Exception {
        AutomationRunHistory history = store();
        int total = AutomationRunHistory.MAX_AUTOMATIONS + 5;
        for (int i = 0; i < total; i++) {
            history.recordNotRun("rule-" + i, AutomationRunHistory.SKIPPED,
                    AutomationRunHistory.SOURCE_TEST, null, "disabled");
        }
        int kept = 0;
        for (int i = 0; i < total; i++) if (history.history("rule-" + i, 1).length() > 0) kept++;
        assertEquals(AutomationRunHistory.MAX_AUTOMATIONS, kept);
        assertEquals(1, history.history("rule-" + (total - 1), 1).length());
    }

    @Test
    public void repeatedNotRunOutcomesCoalesceAndNeverPushRunsOut() throws Exception {
        AutomationRunHistory history = store();
        for (int i = 0; i < 12; i++) {
            history.beginRun("rule", null, "gear", false, Collections.singletonList(action("notification")))
                    .finish(AutomationRunHistory.COMPLETED);
        }
        for (int i = 0; i < 50; i++) {
            history.recordNotRun("rule", AutomationRunHistory.CONDITIONS_NOT_MET,
                    AutomationRunHistory.SOURCE_TRIGGER, "speed", null);
        }
        JSONArray entries = history.history("rule", 20);
        assertEquals(13, entries.length());
        JSONObject coalesced = entries.getJSONObject(0);
        assertEquals("conditions_not_met", coalesced.getString("status"));
        assertEquals(50, coalesced.getInt("count"));
        assertTrue(coalesced.getLong("lastAt") >= coalesced.getLong("at"));
        assertFalse(coalesced.has("run"));

        // Two triggers that alternate keep one row each (the latest on top), not a row per turn.
        for (int i = 0; i < 30; i++) {
            history.recordNotRun("rule", AutomationRunHistory.CONDITIONS_NOT_MET,
                    AutomationRunHistory.SOURCE_TRIGGER, i % 2 == 0 ? "door" : "speed", null);
        }
        entries = history.history("rule", 20);
        assertEquals(14, entries.length());
        assertEquals("speed", entries.getJSONObject(0).getString("trigger"));
        assertEquals(65, entries.getJSONObject(0).getInt("count"));
        assertEquals("door", entries.getJSONObject(1).getString("trigger"));
        assertEquals(15, entries.getJSONObject(1).getInt("count"));
        assertTrue(entries.getJSONObject(2).optBoolean("run"));

        // Distinct non-runs (other triggers, another source) get their own rows, but they never
        // take more than their share of the slots: the twelve runs all stay.
        for (int i = 0; i < 10; i++) {
            history.recordNotRun("rule", AutomationRunHistory.CONDITIONS_NOT_MET,
                    AutomationRunHistory.SOURCE_TRIGGER, "trigger" + i, null);
        }
        history.recordNotRun("rule", AutomationRunHistory.SKIPPED, AutomationRunHistory.SOURCE_TEST,
                null, "disabled");
        entries = history.history("rule", 20);
        int runs = 0;
        int notRuns = 0;
        for (int i = 0; i < entries.length(); i++) {
            if (entries.getJSONObject(i).optBoolean("run")) runs++;
            else notRuns++;
        }
        assertEquals(12, runs);
        assertEquals(AutomationRunHistory.MAX_NOT_RUN_ENTRIES, notRuns);
        assertEquals("skipped", entries.getJSONObject(0).getString("status"));
        assertEquals("test", entries.getJSONObject(0).getString("source"));
        assertEquals("disabled", entries.getJSONObject(0).getString("reason"));
    }

    @Test
    public void failedActionKeepsItsReasonAndTheRunFails() throws Exception {
        AutomationRunHistory history = store();
        AutomationAction notify = action("notification");
        AutomationAction unlock = action("unlock");
        AutomationAction setVar = action("setVariable");
        AutomationAction later = action("pause");
        AutomationRunHistory.Run run = history.beginRun("rule", AutomationRunHistory.SOURCE_TEST, null,
                false, Arrays.asList(notify, unlock, setVar, later));
        run.beginStep(notify);
        run.stepReturned(true, notify, true, false, false, null);
        run.beginStep(unlock);
        run.stepReturned(true, unlock, false, false, false, note("VEHICLE_UNREACHABLE",
                "Couldn't reach the car — try again when the vehicle is awake"));
        run.beginStep(setVar);
        run.stepReturned(true, setVar, true, false, false, null);
        run.finish(AutomationRunHistory.COMPLETED);

        JSONObject entry = history.history("rule", 1).getJSONObject(0);
        assertEquals("failed", entry.getString("status"));
        assertEquals("test", entry.getString("source"));
        assertEquals("unlock", entry.getString("failedAction"));
        assertEquals("vehicle_unreachable", entry.getString("reason"));
        assertEquals("Couldn't reach the car — try again when the vehicle is awake",
                entry.getString("message"));
        assertTrue(entry.getLong("durationMs") >= 0L);
        JSONArray steps = entry.getJSONArray("steps");
        assertEquals(4, steps.length());
        assertEquals("ok", steps.getJSONObject(0).getString("status"));
        assertEquals("unlock", steps.getJSONObject(1).getString("type"));
        assertEquals("failed", steps.getJSONObject(1).getString("status"));
        assertEquals("vehicle_unreachable", steps.getJSONObject(1).getString("reason"));
        assertEquals("ok", steps.getJSONObject(2).getString("status"));
        assertEquals("skipped", steps.getJSONObject(3).getString("status"));

        // The list summary carries the same answer without the steps.
        JSONObject list = new JSONObject().put("rule", new JSONObject().put("name", "x"));
        history.putSummaries(list);
        JSONObject lastRun = list.getJSONObject("rule").getJSONObject("lastRun");
        assertEquals("failed", lastRun.getString("status"));
        assertEquals("unlock", lastRun.getString("failedAction"));
        assertFalse(lastRun.has("steps"));
        assertFalse(list.getJSONObject("rule").has("lastCheck"));
    }

    @Test
    public void nestedFailureIsShownOnItsTopLevelStep() throws Exception {
        AutomationRunHistory history = store();
        AutomationAction ifAction = action("if");
        AutomationAction nested = action("lock");
        AutomationRunHistory.Run run = history.beginRun("rule", null, "door", false,
                Collections.singletonList(ifAction));
        run.beginStep(ifAction);
        run.stepReturned(false, nested, false, false, false, note("not_supported", null));
        run.stepReturned(true, ifAction, true, false, false, null);
        run.finish(AutomationRunHistory.FAILED);

        JSONObject entry = history.history("rule", 1).getJSONObject(0);
        assertEquals("failed", entry.getString("status"));
        assertEquals("lock", entry.getString("failedAction"));
        JSONObject step = entry.getJSONArray("steps").getJSONObject(0);
        assertEquals("if", step.getString("type"));
        assertEquals("failed", step.getString("status"));
        assertEquals("lock", step.getString("failedAction"));
        assertEquals("not_supported", step.getString("reason"));
    }

    @Test
    public void timedOutWaitStopsTheRunAndSkipsTheRest() throws Exception {
        AutomationRunHistory history = store();
        AutomationAction wait = action("waitUntil");
        AutomationAction rest = action("notification");
        AutomationRunHistory.Run run = history.beginRun("rule", null, "gear", true,
                Arrays.asList(wait, rest));
        run.beginStep(wait);
        run.stepReturned(true, wait, true, false, true, note("timed_out", null));
        run.finish(AutomationRunHistory.ABORTED);

        JSONObject entry = history.history("rule", 1).getJSONObject(0);
        assertEquals("aborted", entry.getString("status"));
        assertEquals("else", entry.getString("branch"));
        assertEquals("waitUntil", entry.getString("failedAction"));
        assertEquals("timed_out", entry.getString("reason"));
        JSONArray steps = entry.getJSONArray("steps");
        assertEquals("aborted", steps.getJSONObject(0).getString("status"));
        assertEquals("skipped", steps.getJSONObject(1).getString("status"));
    }

    @Test
    public void aStepThatYieldsIsRecordedOnlyWhenItEnds() throws Exception {
        AutomationRunHistory history = store();
        AutomationAction wait = action("waitUntil");
        AutomationRunHistory.Run run = history.beginRun("rule", null, "gear", false,
                Collections.singletonList(wait));
        run.beginStep(wait);
        run.stepReturned(true, wait, true, true, false, null);
        run.deferred();
        JSONObject waiting = history.history("rule", 1).getJSONObject(0);
        assertEquals("deferred", waiting.getString("status"));
        assertEquals("pending", waiting.getJSONArray("steps").getJSONObject(0).getString("status"));

        run.resumed();
        run.beginStep(wait);
        run.stepReturned(true, wait, true, false, false, null);
        run.finish(AutomationRunHistory.COMPLETED);
        JSONObject done = history.history("rule", 1).getJSONObject(0);
        assertEquals("completed", done.getString("status"));
        assertEquals("ok", done.getJSONArray("steps").getJSONObject(0).getString("status"));
    }

    @Test
    public void historySurvivesARestartAndAnUnfinishedRunBecomesInterrupted() throws Exception {
        AutomationRunHistory history = store();
        AutomationAction unlock = action("unlock");
        AutomationRunHistory.Run failed = history.beginRun("rule", AutomationRunHistory.SOURCE_TRIGGER,
                "gear", false, Collections.singletonList(unlock));
        failed.beginStep(unlock);
        failed.stepReturned(true, unlock, false, false, false, note("rejected", "The car rejected it"));
        failed.finish(AutomationRunHistory.COMPLETED);
        history.recordNotRun("rule", AutomationRunHistory.CONDITIONS_NOT_MET,
                AutomationRunHistory.SOURCE_TRIGGER, "gear", null);
        history.recordNotRun("rule", AutomationRunHistory.CONDITIONS_NOT_MET,
                AutomationRunHistory.SOURCE_TRIGGER, "gear", null);
        history.beginRun("running", AutomationRunHistory.SOURCE_MANUAL, null, false,
                Collections.singletonList(action("pause")));
        history.flush();
        assertTrue(file().isFile());

        AutomationRunHistory reloaded = store();
        JSONArray entries = reloaded.history("rule", 20);
        assertEquals(2, entries.length());
        assertEquals("conditions_not_met", entries.getJSONObject(0).getString("status"));
        assertEquals(2, entries.getJSONObject(0).getInt("count"));
        JSONObject run = entries.getJSONObject(1);
        assertEquals("failed", run.getString("status"));
        assertEquals("rejected", run.getString("reason"));
        assertEquals("The car rejected it", run.getString("message"));
        assertEquals("failed", run.getJSONArray("steps").getJSONObject(0).getString("status"));

        JSONObject unfinished = reloaded.history("running", 1).getJSONObject(0);
        assertEquals("interrupted", unfinished.getString("status"));
        assertEquals("restarted", unfinished.getString("reason"));
        assertEquals("skipped", unfinished.getJSONArray("steps").getJSONObject(0).getString("status"));

        // A reloaded coalesced row keeps coalescing.
        reloaded.recordNotRun("rule", AutomationRunHistory.CONDITIONS_NOT_MET,
                AutomationRunHistory.SOURCE_TRIGGER, "gear", null);
        assertEquals(3, reloaded.history("rule", 1).getJSONObject(0).getInt("count"));
    }

    @Test
    public void missingOrCorruptFilesStartEmptyAndAreReplacedOnTheNextWrite() throws Exception {
        assertEquals(0, store().history("rule", 20).length());

        Files.write(file().toPath(), "{\"version\":1,\"runs\":{\"rule\":[{\"at\":"
                .getBytes(StandardCharsets.UTF_8));
        AutomationRunHistory corrupt = store();
        assertEquals(0, corrupt.history("rule", 20).length());
        corrupt.recordNotRun("rule", AutomationRunHistory.SKIPPED, AutomationRunHistory.SOURCE_TEST,
                null, "disabled");
        corrupt.flush();
        JSONObject saved = new JSONObject(new String(Files.readAllBytes(file().toPath()),
                StandardCharsets.UTF_8));
        assertEquals(1, saved.getJSONObject("runs").getJSONArray("rule").length());

        // Entries that do not validate are dropped one by one; the rest still load.
        Files.write(file().toPath(), ("{\"runs\":{\"rule\":[{\"status\":\"failed\"},"
                + "{\"at\":5,\"status\":\"completed\",\"run\":true,\"steps\":[{\"type\":\"<b>\"}]}],"
                + "\"bad\":\"x\"}}").getBytes(StandardCharsets.UTF_8));
        JSONArray partial = store().history("rule", 20);
        assertEquals(1, partial.length());
        assertEquals("unknown", partial.getJSONObject(0).getJSONArray("steps")
                .getJSONObject(0).getString("type"));
    }

    @Test
    public void writesAreThrottledAndAtomic() throws Exception {
        AutomationRunHistory history = store();
        for (int i = 0; i < 200; i++) {
            history.recordNotRun("rule", AutomationRunHistory.CONDITIONS_NOT_MET,
                    AutomationRunHistory.SOURCE_TRIGGER, "speed", null);
        }
        AutomationAction step = action("notification");
        AutomationRunHistory.Run run = history.beginRun("rule", null, "gear", false,
                Collections.singletonList(step));
        run.beginStep(step);
        run.stepReturned(true, step, true, false, false, null);
        run.finish(AutomationRunHistory.COMPLETED);
        // One pending write for the whole burst, nothing written yet.
        assertEquals(1, scheduled.size());
        assertFalse(file().exists());

        scheduled.remove(0).run();
        assertTrue(file().isFile());
        assertFalse(new File(folder.getRoot(), AutomationRunHistory.FILE_NAME + ".tmp").exists());
        long written = file().lastModified();
        // Nothing changed since: running a stale task, or flushing, does not write again.
        history.flush();
        assertEquals(written, file().lastModified());
        assertTrue(scheduled.isEmpty());

        // A new entry after that write schedules the next one.
        history.recordNotRun("rule", AutomationRunHistory.CONDITIONS_NOT_MET,
                AutomationRunHistory.SOURCE_TRIGGER, "door", null);
        assertEquals(1, scheduled.size());
    }

    @Test
    public void deletingAnAutomationDropsItsHistoryFromMemoryAndDisk() throws Exception {
        AutomationRunHistory history = store();
        history.beginRun("gone", AutomationRunHistory.SOURCE_TEST, null, false, Collections.emptyList())
                .finish(AutomationRunHistory.COMPLETED);
        history.beginRun("kept", AutomationRunHistory.SOURCE_TEST, null, false, Collections.emptyList())
                .finish(AutomationRunHistory.COMPLETED);
        history.notePending("gone", AutomationRunHistory.SOURCE_TRIGGER, "gear");
        history.flush();

        history.remove("gone");
        assertEquals(0, history.history("gone", 20).length());
        assertNull(history.takePending("gone"));
        history.flush();
        AutomationRunHistory reloaded = store();
        assertEquals(0, reloaded.history("gone", 20).length());
        assertEquals(1, reloaded.history("kept", 20).length());

        reloaded.retainOnly(Collections.singletonList("other"));
        assertEquals(0, reloaded.history("kept", 20).length());
    }

    @Test
    public void loadDropsAutomationsDeletedWhileAWriteWasPending() throws Exception {
        AutomationRunHistory history = store();
        history.beginRun("a", null, "gear", false, Collections.emptyList()).finish(AutomationRunHistory.COMPLETED);
        history.beginRun("b", null, "gear", false, Collections.emptyList()).finish(AutomationRunHistory.COMPLETED);
        history.flush();

        AutomationRunHistory known = new AutomationRunHistory(file(), (task, delay) -> { }, "a"::equals);
        assertEquals(1, known.history("a", 20).length());
        assertEquals(0, known.history("b", 20).length());
        // When none of the ids is known (an unreadable automation config) nothing is dropped.
        AutomationRunHistory none = new AutomationRunHistory(file(), (task, delay) -> { }, id -> false);
        assertEquals(1, none.history("b", 20).length());
    }

    @Test
    public void featureAutomationsAndOddIdsAreNotRecorded() throws Exception {
        AutomationRunHistory history = store();
        assertNull(history.beginRun(FeatureAutomations.ID_PREFIX + "owner:key", null, "gear", false,
                Collections.emptyList()));
        history.recordNotRun(FeatureAutomations.ID_PREFIX + "owner:key",
                AutomationRunHistory.CONDITIONS_NOT_MET, null, "gear", null);
        StringBuilder longId = new StringBuilder();
        while (longId.length() <= 200) longId.append('x');
        assertNull(history.beginRun(longId.toString(), null, null, false, Collections.emptyList()));
        assertTrue(scheduled.isEmpty());
    }

    @Test
    public void storedTextNeverCarriesParameterValues() throws Exception {
        AutomationRunHistory history = store();
        AutomationAction api = action("webhook");
        AutomationRunHistory.Run run = history.beginRun("rule", null, "a b<script>", false,
                Collections.singletonList(api));
        run.beginStep(api);
        run.stepReturned(true, api, false, false, false, note("Not A Code!",
                "Webhook https://hooks.example.com/abc?token=s3cr3t failed for +44 20 7946 0958, "
                        + "body=\"hello there\" token=fake-fake-fake-fake path /sdcard/x.txt"));
        run.finish(AutomationRunHistory.FAILED);

        JSONObject entry = history.history("rule", 1).getJSONObject(0);
        assertFalse(entry.has("trigger"));
        assertEquals("failed", entry.getString("reason"));
        String message = entry.getString("message");
        for (String secret : new String[] {"hooks.example.com", "s3cr3t", "7946", "hello there",
                "fake-fake-fake-fake", "sdcard", "x.txt"}) {
            assertFalse(message + " keeps " + secret, message.contains(secret));
        }
        assertTrue(message, message.startsWith("Webhook"));
        assertTrue(message, message.contains("token=…"));
    }

    @Test
    public void sanitizedMessagesStayReadable() throws Exception {
        assertEquals("Couldn't reach the car — try again when the vehicle is awake",
                AutomationRunHistory.sanitizeMessage(
                        "Couldn't reach the car — try again when the vehicle is awake"));
        assertEquals("Try again in 12 s.", AutomationRunHistory.sanitizeMessage("Try again in 12 s."));
        assertEquals("Signed out of BYD cloud: sign in again.",
                AutomationRunHistory.sanitizeMessage("Signed out of BYD cloud: sign in again.\nat x.y(Z)"));
        assertEquals("skipped: key … is not a keycode",
                AutomationRunHistory.sanitizeMessage("skipped: key '42' is not a keycode"));
        assertEquals("Failed: … is a system app",
                AutomationRunHistory.sanitizeMessage("Failed: com.example.app is a system app"));
        assertNull(AutomationRunHistory.sanitizeMessage("https://example.com/x"));
        assertNull(AutomationRunHistory.sanitizeMessage("  "));
        assertNull(AutomationRunHistory.sanitizeMessage(null));
        StringBuilder longText = new StringBuilder();
        while (longText.length() < 400) longText.append("word ");
        String capped = AutomationRunHistory.sanitizeMessage(longText.toString());
        assertEquals(AutomationRunHistory.MAX_MESSAGE_LENGTH, capped.length());
        assertTrue(capped.endsWith("…"));
        assertEquals("vehicle_unreachable", AutomationRunHistory.reasonCode(" VEHICLE_UNREACHABLE "));
        assertNull(AutomationRunHistory.reasonCode("not a code"));
        assertNull(AutomationRunHistory.safeId("../etc"));
        assertNotNull(AutomationRunHistory.safeId("steeringKey"));
    }

    @Test
    public void oversizedHistoryIsTrimmedToFitTheFile() throws Exception {
        AutomationRunHistory history = store();
        List<AutomationAction> plan = new ArrayList<>();
        for (int i = 0; i < AutomationRunHistory.MAX_STEPS + 3; i++) plan.add(action("notification"));
        StringBuilder message = new StringBuilder("Failed ");
        while (message.length() < 190) message.append("because ");
        for (int a = 0; a < 60; a++) {
            for (int i = 0; i < AutomationRunHistory.MAX_ENTRIES; i++) {
                AutomationRunHistory.Run run = history.beginRun("rule-" + a, null, "gear", false, plan);
                for (AutomationAction step : plan) {
                    run.beginStep(step);
                    run.stepReturned(true, step, false, false, false, note("failed", message.toString()));
                }
                run.finish(AutomationRunHistory.FAILED);
            }
        }
        JSONObject full = history.history("rule-0", 1).getJSONObject(0);
        assertEquals(AutomationRunHistory.MAX_STEPS, full.getJSONArray("steps").length());
        assertEquals(3, full.getInt("moreSteps"));

        history.flush();
        assertTrue(file().length() <= AutomationRunHistory.MAX_FILE_BYTES);
        Map<String, Integer> sizes = new HashMap<>();
        AutomationRunHistory reloaded = store();
        for (int a = 0; a < 60; a++) sizes.put("rule-" + a, reloaded.history("rule-" + a, 20).length());
        assertTrue(sizes.toString(), sizes.get("rule-59") >= 1);
        assertTrue(reloaded.history("rule-59", 1).getJSONObject(0).optBoolean("run"));
    }
}
