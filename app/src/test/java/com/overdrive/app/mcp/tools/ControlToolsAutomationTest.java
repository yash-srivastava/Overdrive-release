package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.mcp.McpErrors;
import com.overdrive.app.mcp.McpToolResult;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** run_automation: finding the automation by id or name, and which automations an agent may run. */
public class ControlToolsAutomationTest {

    private static ControlLogic.AutomationEntry a(String id, String name) {
        return new ControlLogic.AutomationEntry(id, name, "automatic");
    }

    @Test
    public void aUniqueCaseInsensitiveNameIsChosen() throws Exception {
        List<ControlLogic.AutomationEntry> all = Arrays.asList(a("a1", "Morning routine"), a("a2", "Evening"));
        ControlLogic.Choice c = ControlLogic.chooseAutomation(null, "  MORNING   routine ", all);
        assertNull(c.error);
        assertEquals("a1", c.automation.id);
        assertEquals("a2", ControlLogic.chooseAutomation("a2", null, all).automation.id);
    }

    @Test
    public void anAmbiguousNameReturnsUpToFiveCandidates() throws Exception {
        List<ControlLogic.AutomationEntry> all = new ArrayList<>();
        for (int i = 0; i < 7; i++) all.add(a("id" + i, i % 2 == 0 ? "Warm up" : "WARM UP"));
        all.add(a("other", "Cool down"));
        ControlLogic.Choice c = ControlLogic.chooseAutomation(null, "warm up", all);
        assertNull(c.automation);
        assertEquals(McpErrors.INVALID_ARGUMENT, c.error.errorCode());
        JSONObject details = details(c.error);
        JSONArray candidates = details.getJSONArray("candidates");
        assertEquals(5, candidates.length());
        assertEquals(2, details.getInt("more"));
        assertEquals("id0", candidates.getJSONObject(0).getString("id"));
        assertEquals("Warm up", candidates.getJSONObject(0).getString("name"));
        assertTrue(message(c.error).contains("Ask the user which one"));
    }

    @Test
    public void aNearNameReturnsCandidatesInsteadOfGuessing() throws Exception {
        List<ControlLogic.AutomationEntry> all = Arrays.asList(a("w1", "Morning warm-up"),
                a("w2", "Morning cool-down"), a("n1", "Night"));
        ControlLogic.Choice c = ControlLogic.chooseAutomation(null, "morning", all);
        assertNull(c.automation);
        assertEquals(McpErrors.INVALID_ARGUMENT, c.error.errorCode());
        assertEquals(2, details(c.error).getJSONArray("candidates").length());

        ControlLogic.Choice wider = ControlLogic.chooseAutomation(null, "please run night now", all);
        assertEquals("the agent's longer phrase contains the name: still only a candidate",
                McpErrors.INVALID_ARGUMENT, wider.error.errorCode());
        assertEquals("n1", details(wider.error).getJSONArray("candidates").getJSONObject(0).getString("id"));
    }

    @Test
    public void noMatchIsNotFoundAndShortNamesDontMatchEverything() throws Exception {
        List<ControlLogic.AutomationEntry> all = Arrays.asList(a("x", "A"), a("y", "Go"), a("z", ""));
        assertEquals(McpErrors.NOT_FOUND, ControlLogic.chooseAutomation(null, "Warm car", all).error.errorCode());
        assertEquals(McpErrors.NOT_FOUND, ControlLogic.chooseAutomation("nope", null, all).error.errorCode());
        assertEquals("an unnamed automation never matches a name",
                McpErrors.NOT_FOUND, ControlLogic.chooseAutomation(null, "zz", all).error.errorCode());
        assertEquals(McpErrors.NOT_FOUND, ControlLogic.chooseAutomation(null, "x",
                Collections.<ControlLogic.AutomationEntry>emptyList()).error.errorCode());
    }

    @Test
    public void eitherTheListedOrTheSavedNameFindsTheAutomation() throws Exception {
        String saved = "Warm up  https://example.com/go";
        String listed = "Warm up [link]";
        List<ControlLogic.AutomationEntry> all = Arrays.asList(
                new ControlLogic.AutomationEntry("w1", listed, saved, "manual"), a("n1", "Night"));
        assertEquals("w1", ControlLogic.chooseAutomation(null, listed, all).automation.id);
        assertEquals("w1", ControlLogic.chooseAutomation(null, saved, all).automation.id);
        assertEquals("w1", ControlLogic.chooseAutomation(null, "WARM UP https://example.com/go", all).automation.id);
        ControlLogic.Choice near = ControlLogic.chooseAutomation(null, "warm", all);
        assertEquals(McpErrors.INVALID_ARGUMENT, near.error.errorCode());
        assertEquals("candidates carry the listed name", listed,
                details(near.error).getJSONArray("candidates").getJSONObject(0).getString("name"));
        assertEquals("the three-argument form keeps one name for both", "Night",
                a("n2", "Night").rawName);
    }

    @Test
    public void anIdMatchesExactlyNotByName() throws Exception {
        List<ControlLogic.AutomationEntry> all = Arrays.asList(a("Morning", "Other"), a("m2", "Morning"));
        assertEquals("Morning", ControlLogic.chooseAutomation("Morning", null, all).automation.id);
        assertEquals(McpErrors.NOT_FOUND, ControlLogic.chooseAutomation("morning", null, all).error.errorCode());
    }

    @Test
    public void refusalsNameTheAutomationAndTheAction() throws Exception {
        ControlLogic.AutomationEntry night = new ControlLogic.AutomationEntry("n1", "Night", "disabled");
        McpToolResult disabled = ControlLogic.automationDisabled(night);
        assertEquals(McpErrors.NOT_SUPPORTED, disabled.errorCode());
        assertEquals("disabled", details(disabled).getString("mode"));
        McpToolResult policy = ControlLogic.automationRefusedByPolicy(a("o1", "Open up"), "unlock");
        assertTrue(message(policy).contains("(unlock)"));
        assertEquals("run automation “Open up”", policy.auditSummary());
        McpToolResult ok = ControlLogic.automationStartResult(a("o1", "Open up"),
                new ControlLogic.AutomationStart("started", null));
        assertFalse(ok.isError());
        assertTrue(ok.structured().getBoolean("started"));
        assertEquals("o1", ok.structured().getJSONObject("automation").getString("id"));
        McpToolResult changed = ControlLogic.automationStartResult(a("o1", "Open up"),
                new ControlLogic.AutomationStart("skipped", ControlLogic.RUN_REFUSED_AUTOMATION));
        assertEquals(McpErrors.NOT_SUPPORTED, changed.errorCode());
        assertTrue(message(changed).contains("“Open up” changed just now"));
        McpToolResult locked = ControlLogic.automationStartResult(a("o1", "Open up"),
                new ControlLogic.AutomationStart("skipped", ControlLogic.RUN_REFUSED_LOCK));
        assertEquals(McpErrors.STEPUP_REQUIRED, locked.errorCode());
        assertTrue(message(locked).contains("Face ID / fingerprint lock covers running an automation"));
    }

    @Test
    public void theStartCheckRefusesOnEveryChangeInTheOrderTheAgentCanAct() throws Exception {
        assertNull(ControlLogic.agentRunRefusal(true, true, true, false, false, false, true));
        assertEquals(ControlLogic.RUN_REFUSED_AGENT_ACCESS,
                ControlLogic.agentRunRefusal(false, false, false, true, true, true, false));
        assertEquals(ControlLogic.RUN_REFUSED_TOKEN,
                ControlLogic.agentRunRefusal(true, false, false, true, true, true, false));
        assertEquals(ControlLogic.RUN_REFUSED_CONTROL,
                ControlLogic.agentRunRefusal(true, true, false, true, true, true, false));
        assertEquals(ControlLogic.RUN_REFUSED_LOCK,
                ControlLogic.agentRunRefusal(true, true, true, true, true, true, false));
        assertEquals(ControlLogic.RUN_REFUSED_SERVICE,
                ControlLogic.agentRunRefusal(true, true, true, false, true, false, false));
        assertEquals(ControlLogic.RUN_REFUSED_SERVICE,
                ControlLogic.agentRunRefusal(true, true, true, false, false, true, false));
        assertEquals(ControlLogic.RUN_REFUSED_AUTOMATION,
                ControlLogic.agentRunRefusal(true, true, true, false, false, false, false));
    }

    // ── the policy walker ──

    private static AutomationAction act(String type) {
        return new AutomationAction(type, new HashMap<String, Object>());
    }

    private static AutomationAction branch(String type, List<AutomationAction> then, List<AutomationAction> otherwise) {
        return new AutomationAction(type, new HashMap<String, Object>(), then, otherwise);
    }

    private static AutomationAction pause(long ms) {
        Map<String, Object> vars = new HashMap<>();
        vars.put("milliseconds", ms);
        return new AutomationAction("pause", vars);
    }

    private static AutomationAction pauseText(String ms) {
        Map<String, Object> vars = new HashMap<>();
        vars.put("milliseconds", ms);
        return new AutomationAction("pause", vars);
    }

    private static AutomationAction group(String id) {
        Map<String, Object> vars = new HashMap<>();
        vars.put("groupId", id);
        return new AutomationAction("actionGroup", vars);
    }

    @Test
    public void comfortActionsLockSentryAndShortPausesAreAllowed() throws Exception {
        assertTrue(ControlAutomationPolicy.check(Arrays.asList(act("setAc"), act("seat"), act("steeringHeat"),
                act("notification"), pause(5_000), act("lock"), pause(10_000), act("surveillance")), null).allowed);
        assertTrue(ControlAutomationPolicy.check(Collections.<AutomationAction>emptyList(), null).allowed);
        assertTrue("a pause without a length doesn't pause", ControlAutomationPolicy.check(
                Arrays.asList(act("pause"), pause(15_000)), null).allowed);
    }

    @Test
    public void agentRunsMustBeShortNoWaitsNoLoopsAndAtMostFifteenSecondsOfPauses() throws Exception {
        for (String type : new String[] {"waitUntil", "waitUntilState", "loop"}) {
            ControlAutomationPolicy.Verdict v = ControlAutomationPolicy.check(
                    Arrays.asList(act("setAc"), act(type)), null);
            assertFalse(type, v.allowed);
            assertEquals(type, v.offendingType);
            assertTrue(type, ControlLogic.notShort(v.offendingType));
        }
        assertEquals(ControlAutomationPolicy.TOO_LONG, ControlAutomationPolicy.check(
                Arrays.asList(pause(10_000), act("setAc"), pause(5_001)), null).offendingType);
        assertEquals("text lengths count too", ControlAutomationPolicy.TOO_LONG, ControlAutomationPolicy.check(
                Collections.singletonList(pauseText("16000")), null).offendingType);
        assertTrue("a negative or unreadable length is no pause", ControlAutomationPolicy.check(
                Arrays.asList(pause(-50_000), pauseText("soon"), pause(15_000)), null).allowed);

        Map<String, List<AutomationAction>> groups = new HashMap<>();
        groups.put("wait", Collections.singletonList(pause(10_000)));
        ControlAutomationPolicy.Groups resolver = groups::get;
        assertTrue(ControlAutomationPolicy.check(Collections.singletonList(group("wait")), resolver).allowed);
        assertEquals("every use of a group counts", ControlAutomationPolicy.TOO_LONG, ControlAutomationPolicy.check(
                Arrays.asList(group("wait"), group("wait")), resolver).offendingType);
        assertEquals("both branches of an if count", ControlAutomationPolicy.TOO_LONG,
                ControlAutomationPolicy.check(Collections.singletonList(branch("if",
                        Collections.singletonList(pause(8_000)), Collections.singletonList(pause(8_000)))), null)
                        .offendingType);
        assertEquals("a loop is refused before its body", "loop", ControlAutomationPolicy.check(
                Collections.singletonList(branch("loop", Collections.singletonList(act("setAc")), null)), null)
                .offendingType);
        assertFalse(ControlAutomationPolicy.agentMayRun("a1", "manual",
                Arrays.asList(pause(20_000), act("setAc")), null));

        McpToolResult tooLong = ControlLogic.automationRefusedByPolicy(a("o1", "Slow warm-up"),
                ControlAutomationPolicy.TOO_LONG);
        assertTrue(message(tooLong).contains("isn't short enough"));
        assertTrue(message(tooLong).contains("15 s"));

        McpToolResult opensAnApp = ControlLogic.automationRefusedByPolicy(a("o2", "Morning"), "openApp");
        assertTrue(message(opensAnApp).contains("(openApp)"));
        assertTrue("says what an agent may run", message(opensAnApp).contains("agents run only climate, seat,"));
    }

    @Test
    public void eachStepIsCheckedAsItRunsWithTheRunsPauseTimeSoFar() throws Exception {
        long[] tally = new long[2];
        assertNull("if and groups pass as containers; their bodies are checked as they run",
                ControlAutomationPolicy.stepRefusal(act("if"), tally));
        assertNull(ControlAutomationPolicy.stepRefusal(group("anything"), tally));
        assertNull(ControlAutomationPolicy.stepRefusal(act("setAc"), tally));
        assertEquals("unlock", ControlAutomationPolicy.stepRefusal(act("unlock"), tally));
        assertEquals("setVariable", ControlAutomationPolicy.stepRefusal(act("setVariable"), tally));
        assertEquals("loop", ControlAutomationPolicy.stepRefusal(act("loop"), tally));
        assertEquals("openApp", ControlAutomationPolicy.stepRefusal(act("openApp"), tally));
        assertEquals("null", ControlAutomationPolicy.stepRefusal(null, tally));
        assertEquals("null", ControlAutomationPolicy.stepRefusal(act(null), tally));
        assertNull(ControlAutomationPolicy.stepRefusal(pause(9_000), tally));
        assertNull(ControlAutomationPolicy.stepRefusal(pause(6_000), tally));
        assertEquals(15_000L, tally[0]);
        assertEquals("every step asked about counts", 11L, tally[1]);
        assertEquals("pause time adds up as it runs", ControlAutomationPolicy.TOO_LONG,
                ControlAutomationPolicy.stepRefusal(pause(1), tally));
    }

    @Test
    public void theStepCapHoldsAsTheRunGoesToo() throws Exception {
        long[] tally = new long[2];
        for (int i = 0; i < ControlAutomationPolicy.MAX_STEPS; i++) {
            AutomationAction step = i % 2 == 0 ? act("setAc") : group("g");
            assertNull("step " + i, ControlAutomationPolicy.stepRefusal(step, tally));
        }
        assertEquals((long) ControlAutomationPolicy.MAX_STEPS, tally[1]);
        assertEquals("one more step, of any kind, is past the cap", ControlAutomationPolicy.TOO_BIG,
                ControlAutomationPolicy.stepRefusal(act("setAc"), tally));
        assertEquals(ControlAutomationPolicy.TOO_BIG, ControlAutomationPolicy.stepRefusal(act("if"), tally));
        assertEquals("no pause time was taken by those", 0L, tally[0]);
    }

    @Test
    public void theWalkAndTheRunCountStepsAlike() throws Exception {
        // A flat list exactly at the cap passes the walk; one more step (container or not) doesn't.
        List<AutomationAction> atCap = new java.util.ArrayList<>();
        for (int i = 0; i < ControlAutomationPolicy.MAX_STEPS; i++) atCap.add(act("setAc"));
        assertTrue(ControlAutomationPolicy.check(atCap, null).allowed);
        List<AutomationAction> overByOne = new java.util.ArrayList<>(atCap);
        overByOne.add(act("speak"));
        assertEquals(ControlAutomationPolicy.TOO_BIG, ControlAutomationPolicy.check(overByOne, null).offendingType);

        // An if holding MAX_STEPS - 1 steps is MAX_STEPS steps in both counts.
        List<AutomationAction> body = new java.util.ArrayList<>(atCap.subList(1, atCap.size()));
        List<AutomationAction> oneIf = Collections.singletonList(branch("if", body, null));
        assertTrue(ControlAutomationPolicy.check(oneIf, null).allowed);
        long[] tally = new long[2];
        assertNull(ControlAutomationPolicy.stepRefusal(oneIf.get(0), tally));
        for (AutomationAction step : body) assertNull(ControlAutomationPolicy.stepRefusal(step, tally));
        assertEquals((long) ControlAutomationPolicy.MAX_STEPS, tally[1]);
        List<AutomationAction> ifAndOneMore = Arrays.asList(branch("if", body, null), act("setAc"));
        assertEquals(ControlAutomationPolicy.TOO_BIG, ControlAutomationPolicy.check(ifAndOneMore, null).offendingType);
    }

    @Test
    public void theAllowlistIsComfortRoutinesAndHarmlessOutputOnly() throws Exception {
        assertEquals(new java.util.HashSet<>(Arrays.asList(
                "setAc", "setAcTemp", "stepAcTemp", "setAcFan", "stepAcFan", "recirculation", "airflow", "maxCool",
                "ventMode", "acAuto", "frontDefrost", "rearDefrost", "seat", "steeringHeat",
                "notification", "speak", "playAudio", "stopAudio", "pause", "lock", "surveillance")),
                ControlAutomationPolicy.ALLOWLIST);
        // ambientPower fires the owner's "Ambient light on/off" trigger, like a variable write fires its own.
        for (String type : new String[] {"openApp", "openAppSplit", "openAppsSplit", "mediaControl", "mediaVolume",
                "channelVolume", "engineSound", "drl", "hudPower", "screenPower", "showToast", "showDialog",
                "ambientPower", "manualClip"}) {
            assertFalse(type, ControlAutomationPolicy.ALLOWLIST.contains(type));
            ControlAutomationPolicy.Verdict v = ControlAutomationPolicy.check(
                    Arrays.asList(act("setAc"), act(type), act("speak")), null);
            assertFalse(type, v.allowed);
            assertEquals(type, v.offendingType);
            assertEquals(type, ControlAutomationPolicy.stepRefusal(act(type), new long[2]));
            assertFalse(type, ControlAutomationPolicy.agentMayRun("a1", "manual",
                    Collections.singletonList(act(type)), null));
        }
        assertTrue("the comfort steps and outputs still pass", ControlAutomationPolicy.check(Arrays.asList(
                act("setAcTemp"), act("seat"), act("steeringHeat"),
                act("notification"), act("speak"), act("playAudio"), act("stopAudio"), pause(2_000), act("lock"),
                act("surveillance")), null).allowed);
    }

    @Test
    public void aHugeAutomationIsRefusedWithoutWalkingEveryPath() throws Exception {
        // 4 references per level, 8 levels deep: 4^8 paths, refused once the walk passes the step cap.
        Map<String, List<AutomationAction>> groups = new HashMap<>();
        for (int level = 0; level < 8; level++) {
            String next = "g" + (level + 1);
            groups.put("g" + level, Arrays.asList(group(next), group(next), group(next), group(next)));
        }
        groups.put("g8", Collections.singletonList(act("setAc")));
        long started = System.nanoTime();
        ControlAutomationPolicy.Verdict v = ControlAutomationPolicy.check(
                Collections.singletonList(group("g0")), groups::get);
        assertEquals(ControlAutomationPolicy.TOO_BIG, v.offendingType);
        assertTrue(ControlLogic.notShort(v.offendingType));
        assertTrue("bounded", System.nanoTime() - started < 2_000_000_000L);
    }

    @Test
    public void variableWritesAreRefusedBecauseTheyFireOtherAutomations() throws Exception {
        for (String type : new String[] {"setVariable", "incrementVariable", "computeVariable",
                "captureVariable"}) {
            ControlAutomationPolicy.Verdict v = ControlAutomationPolicy.check(
                    Arrays.asList(act("setAc"), act(type)), null);
            assertFalse(type, v.allowed);
            assertEquals(type, v.offendingType);
            assertFalse(type, ControlAutomationPolicy.ALLOWLIST.contains(type));
        }
    }

    @Test
    public void agentMayRunIsRunAutomationsOwnAnswer() throws Exception {
        List<AutomationAction> fine = Arrays.asList(act("setAc"), act("seat"));
        List<AutomationAction> unlock = Arrays.asList(act("setAc"), act("unlock"));
        assertTrue(ControlAutomationPolicy.agentMayRun("a1", "automatic", fine, null));
        assertTrue(ControlAutomationPolicy.agentMayRun("a1", "manual", fine, null));
        assertFalse(ControlAutomationPolicy.agentMayRun("a1", "disabled", fine, null));
        assertFalse(ControlAutomationPolicy.agentMayRun("a1", null, fine, null));
        assertFalse(ControlAutomationPolicy.agentMayRun("a1", "automatic", unlock, null));
        assertFalse(ControlAutomationPolicy.agentMayRun("a1", "automatic", null, null));
        assertFalse("its id must fit a route path", ControlAutomationPolicy.agentMayRun("we ird", "automatic", fine,
                null));
        assertFalse(ControlAutomationPolicy.agentMayRun(null, "automatic", fine, null));
        assertFalse(ControlAutomationPolicy.agentMayRun("a1", null));
    }

    @Test
    public void modeReadsTheStoredAutomationLikeTheAssistant() throws Exception {
        assertEquals("automatic", ControlAutomationPolicy.modeOf(new JSONObject().put("disabled", false)));
        assertEquals("automatic", ControlAutomationPolicy.modeOf(new JSONObject()));
        assertEquals("manual", ControlAutomationPolicy.modeOf(
                new JSONObject().put("disabled", true).put("manualOnly", true)));
        assertEquals("disabled", ControlAutomationPolicy.modeOf(new JSONObject().put("disabled", true)));
        assertEquals("disabled", ControlAutomationPolicy.modeOf(null));
        assertTrue(ControlAutomationPolicy.runnableMode("automatic"));
        assertTrue(ControlAutomationPolicy.runnableMode("manual"));
        assertFalse(ControlAutomationPolicy.runnableMode("disabled"));
        assertFalse(ControlAutomationPolicy.runnableMode(null));
    }

    @Test
    public void anythingAnAgentMayNotDoRefusesTheWholeAutomation() throws Exception {
        for (String type : new String[] {"unlock", "shell", "api", "mqttPublish", "windows", "windowsAll",
                "windowsVent", "windowsPreset", "sunroof", "sunshade", "tailgate", "powerOn", "powerOff", "iviReboot",
                "adas_aeb", "esp_control", "driveMode", "automationControl", "featureEvent", "setVariable",
                "openApp", "mediaControl", "mediaVolume", "drl", "hudPower", "screenPower", "showDialog",
                "ambientPower", "somethingNew"}) {
            ControlAutomationPolicy.Verdict v = ControlAutomationPolicy.check(
                    Arrays.asList(act("setAc"), act(type), act("notification")), null);
            assertFalse(type, v.allowed);
            assertEquals(type, v.offendingType);
        }
    }

    @Test
    public void nestedBranchesAndGroupsAreWalked() throws Exception {
        assertEquals("shell", ControlAutomationPolicy.check(Collections.singletonList(
                branch("if", Collections.singletonList(act("setAc")),
                        Collections.singletonList(act("shell")))), null).offendingType);
        assertTrue(ControlAutomationPolicy.check(Collections.singletonList(
                branch("if", Arrays.asList(act("pause"), act("speak")), null)), null).allowed);

        Map<String, List<AutomationAction>> groups = new HashMap<>();
        groups.put("ok", Collections.singletonList(act("lock")));
        groups.put("bad", Collections.singletonList(act("unlock")));
        groups.put("loop", Collections.singletonList(group("loop")));
        ControlAutomationPolicy.Groups resolver = groups::get;
        assertTrue(ControlAutomationPolicy.check(Arrays.asList(group("ok"), group("ok")), resolver).allowed);
        assertEquals("unlock", ControlAutomationPolicy.check(Collections.singletonList(group("bad")), resolver)
                .offendingType);
        assertEquals("cycle", ControlAutomationPolicy.check(Collections.singletonList(group("loop")), resolver)
                .offendingType);
        assertEquals("a group that doesn't exist refuses", ControlAutomationPolicy.MISSING_GROUP,
                ControlAutomationPolicy.check(Collections.singletonList(group("gone")), resolver).offendingType);
        assertEquals(ControlAutomationPolicy.MISSING_GROUP, ControlAutomationPolicy.check(
                Collections.singletonList(group("ok")), null).offendingType);
        assertEquals(ControlAutomationPolicy.MISSING_GROUP, ControlAutomationPolicy.check(Collections.singletonList(
                new AutomationAction("actionGroup", new HashMap<String, Object>())), resolver).offendingType);
    }

    @Test
    public void malformedOrDeepAutomationsRefuse() throws Exception {
        assertEquals("no such automation", ControlAutomationPolicy.GONE,
                ControlAutomationPolicy.check(null, null).offendingType);
        assertEquals("null", ControlAutomationPolicy.check(Arrays.asList(act("setAc"), null), null).offendingType);
        assertEquals("null", ControlAutomationPolicy.check(Collections.singletonList(act(null)), null).offendingType);
        AutomationAction deep = act("setAc");
        for (int i = 0; i <= ControlAutomationPolicy.MAX_DEPTH + 1; i++) {
            deep = branch("if", Collections.singletonList(deep), null);
        }
        assertEquals("depth", ControlAutomationPolicy.check(Collections.singletonList(deep), null).offendingType);
        assertTrue(ControlAutomationPolicy.check(Collections.singletonList(
                branch("if", Collections.singletonList(act("setAc")), null)), null).allowed);
    }

    @Test
    public void aBrokenAutomationSaysSoRatherThanBlamingAStep() throws Exception {
        for (String problem : new String[] {ControlAutomationPolicy.NO_STEP, ControlAutomationPolicy.MISSING_GROUP,
                ControlAutomationPolicy.CYCLE, ControlAutomationPolicy.TOO_DEEP}) {
            assertTrue(problem, ControlAutomationPolicy.broken(problem));
            McpToolResult r = ControlLogic.automationRefusedByPolicy(a("b1", "Odd one"), problem);
            assertEquals(problem, McpErrors.NOT_SUPPORTED, r.errorCode());
            assertTrue(problem, message(r).contains("is broken or nested too deeply for an agent to run"));
            assertTrue(problem, message(r).contains("more than 16 levels of nesting"));
            assertFalse(problem, message(r).contains("may not trigger"));
            assertEquals(problem, details(r).getString("problem"));
            assertFalse(problem, details(r).has("action"));
        }
        for (String notBroken : new String[] {"openApp", "unlock", "actionGroup", ControlAutomationPolicy.TOO_LONG,
                ControlAutomationPolicy.TOO_BIG, ControlAutomationPolicy.GONE, ControlAutomationPolicy.CHANGED}) {
            assertFalse(notBroken, ControlAutomationPolicy.broken(notBroken));
        }

        McpToolResult gone = ControlLogic.automationRefusedByPolicy(a("g1", "Old one"), ControlAutomationPolicy.GONE);
        assertEquals("deleted just now", McpErrors.NOT_FOUND, gone.errorCode());
        assertTrue(message(gone).contains("isn't saved on the car any more"));

        McpToolResult forbidden = ControlLogic.automationRefusedByPolicy(a("f1", "Morning"), "drl");
        assertEquals(McpErrors.NOT_SUPPORTED, forbidden.errorCode());
        assertTrue(message(forbidden).contains("may not trigger (drl)"));
        assertFalse(message(forbidden).contains("ambient"));
        assertEquals("drl", details(forbidden).getString("action"));
    }

    @Test
    public void startRefusalNamesWhyAnAgentMayNotStartIt() throws Exception {
        List<AutomationAction> fine = Arrays.asList(act("setAc"), act("seat"));
        assertNull(ControlAutomationPolicy.startRefusal("a1", "manual", fine, null));
        assertNull(ControlAutomationPolicy.startRefusal("a1", "automatic", fine, null));
        assertEquals(ControlAutomationPolicy.BAD_ID, ControlAutomationPolicy.startRefusal("we ird", "manual", fine,
                null));
        assertEquals(ControlAutomationPolicy.GONE, ControlAutomationPolicy.startRefusal("a1", "manual", null, null));
        assertEquals(ControlAutomationPolicy.SWITCHED_OFF, ControlAutomationPolicy.startRefusal("a1", "disabled",
                fine, null));
        assertEquals("ambientPower", ControlAutomationPolicy.startRefusal("a1", "automatic",
                Arrays.asList(act("setAc"), act("ambientPower")), null));
        assertEquals(ControlAutomationPolicy.MISSING_GROUP, ControlAutomationPolicy.startRefusal("a1", "manual",
                Collections.singletonList(group("nowhere")), null));
    }

    @Test
    public void aRunEndsOnceItsAutomationIsReplacedSwitchedOffOrDeleted() throws Exception {
        List<AutomationAction> started = Arrays.asList(act("setAc"), pause(1_000));
        assertNull(ControlAutomationPolicy.changedSinceStart(started, started, "manual"));
        assertNull("automatic or manual, it may still run",
                ControlAutomationPolicy.changedSinceStart(started, started, "automatic"));
        assertEquals("saved again, even with the same steps", ControlAutomationPolicy.CHANGED,
                ControlAutomationPolicy.changedSinceStart(started, new ArrayList<>(started), "manual"));
        assertEquals(ControlAutomationPolicy.GONE, ControlAutomationPolicy.changedSinceStart(started, null, "manual"));
        assertEquals(ControlAutomationPolicy.SWITCHED_OFF,
                ControlAutomationPolicy.changedSinceStart(started, started, "disabled"));
        assertEquals(ControlAutomationPolicy.SWITCHED_OFF,
                ControlAutomationPolicy.changedSinceStart(started, started, null));
        assertEquals("never started", ControlAutomationPolicy.CHANGED,
                ControlAutomationPolicy.changedSinceStart(null, started, "manual"));
    }

    private static JSONObject details(McpToolResult r) throws Exception {
        return r.structured().getJSONObject("error").getJSONObject("details");
    }

    private static String message(McpToolResult r) throws Exception {
        return r.structured().getJSONObject("error").getString("message");
    }
}
