package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.ActionGroups;
import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.automation.Automations;
import com.overdrive.app.automation.action.SetVariableAction;
import com.overdrive.app.automation.value.Value;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.server.AutomationApiHandler;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** An agent's Run now: never queued behind another explicit run, and checked again right before it starts. */
public class ControlToolsAutomationRunTest {

    private String groupId;
    private String automationId;
    private String secondGroupId;

    /** A step check that lets every step run (the handler's own checks still apply). */
    private static final java.util.function.Function<com.overdrive.app.automation.AutomationAction, String>
            ANY_STEP = step -> null;

    @BeforeClass
    public static void muteAndroidLog() {
        DaemonLogger.Config cfg = new DaemonLogger.Config();
        cfg.enableConsoleLog = false;
        cfg.enableFileLog = false;
        cfg.enableStdoutLog = true;
        DaemonLogger.configure(cfg);
    }

    @After
    public void cleanup() throws InterruptedException {
        if (groupId != null) ActionGroups.delete(groupId);
        if (secondGroupId != null) ActionGroups.delete(secondGroupId);
        if (automationId != null) Automations.deleteAutomation(automationId);
        // Let this test's runs finish so the next test starts with the runners idle.
        awaitNotBusy("cleanup");
    }

    @Test
    public void aRefusalAtStartSkipsTheRunAndSaysWhy() throws Exception {
        awaitNotBusy("idle");
        AutomationApiHandler.AgentRun run = runWhenIdle("never-runs",
                () -> ControlLogic.RUN_REFUSED_LOCK, ANY_STEP, 2_000L);
        assertEquals("skipped", run.state);
        assertEquals(ControlLogic.RUN_REFUSED_LOCK, run.skippedBecause);
        assertEquals("skipped", awaitNotBusy("never-runs-again").state);
    }

    @Test
    public void anAgentRunNotStartedInTimeIsQueuedAndTheNextOneIsBusy() throws Exception {
        awaitNotBusy("idle");
        CountDownLatch hold = new CountDownLatch(1);
        try {
            java.util.function.Supplier<String> held = () -> {
                try {
                    hold.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return ControlLogic.RUN_REFUSED_AUTOMATION;
            };
            AutomationApiHandler.AgentRun first = runWhenIdle("held", held, ANY_STEP, 50L);
            assertEquals("queued", first.state);
            assertEquals("busy", AutomationApiHandler.runForAgent("other", () -> null, ANY_STEP, 50L).state);
        } finally {
            hold.countDown();
        }
        assertEquals("accepted again once the first one ended", "skipped", awaitNotBusy("again").state);
    }

    @Test
    public void theHandlerItselfRefusesWhileAutomationsArePaused() throws Exception {
        awaitNotBusy("idle");
        boolean wasPaused = Automations.isServiceModeDisabled();
        Automations.setServiceModeDisabled(true);
        try {
            AtomicBoolean asked = new AtomicBoolean();
            AutomationApiHandler.AgentRun run = runWhenIdle("paused", () -> {
                asked.set(true);
                return null;
            }, ANY_STEP, 2_000L);
            assertEquals("skipped", run.state);
            assertEquals(ControlLogic.RUN_REFUSED_SERVICE, run.skippedBecause);
            assertFalse("refused before anything was queued", asked.get());
        } finally {
            Automations.setServiceModeDisabled(wasPaused);
        }
        assertEquals("nothing was left counted", "skipped", awaitNotBusy("after").state);
    }

    @Test
    public void aNameAsGetAutomationsListsItFindsItsAutomation() throws Exception {
        automationId = "agent-name-" + UUID.randomUUID().toString().substring(0, 8);
        StringBuilder raw = new StringBuilder("Warm\tup  the car https://example.com/a/b ");
        while (raw.length() < 120) raw.append('x');
        assertTrue(Automations.updateAutomation(automationId, new JSONObject()
                .put("triggers", new JSONArray().put(new JSONObject().put("type", "variable")
                        .put("variables", new JSONObject().put("name", "agent_name_" + automationId))))
                .put("conditions", new JSONArray())
                .put("delay", 0)
                .put("actions", new JSONArray().put(new JSONObject().put("type", "pause")
                        .put("variables", new JSONObject().put("milliseconds", 0))))
                .put("name", raw.toString())
                .put("disabled", true)
                .put("manualOnly", true)));

        String listed = ReadFormat.text(raw.toString(), 80);
        assertTrue(listed, listed.contains("[link]") && listed.endsWith("…") && listed.length() == 80);
        List<ControlLogic.AutomationEntry> entries = ControlCar.LIVE.automations();
        ControlLogic.AutomationEntry mine = null;
        for (ControlLogic.AutomationEntry e : entries) {
            if (automationId.equals(e.id)) mine = e;
        }
        assertEquals("the agent's list carries the listed name", listed, mine.name);
        assertEquals("and the saved one", raw.toString(), mine.rawName);
        assertEquals(automationId, ControlLogic.chooseAutomation(null, listed, entries).automation.id);
        assertEquals(automationId, ControlLogic.chooseAutomation(null, raw.toString(), entries).automation.id);
    }

    @Test
    public void anAgentStopEndsTheChainBeforeItsNextStepWithoutAnyInterrupt() throws Exception {
        Assume.assumeTrue("needs automations running", !Automations.isServiceModeDisabled());
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String output = "agent_stop_out_" + suffix;
        automationId = "agent-stop-" + suffix;
        assertTrue(Automations.updateAutomation(automationId, new JSONObject()
                .put("triggers", new JSONArray().put(new JSONObject().put("type", "variable")
                        .put("variables", new JSONObject().put("name", "agent_stop_" + suffix))))
                .put("conditions", new JSONArray())
                .put("delay", 0)
                .put("actions", new JSONArray().put(setVariable(output, "first")).put(setVariable(output, "second")))
                .put("name", "agent stop " + suffix)
                .put("disabled", true)
                .put("manualOnly", true)));

        Automations.updateObservedEdge(SetVariableAction.variableEvent(output), "reset");
        Automations.triggerExplicitActionsForAgent(automationId, step -> false);
        assertEquals("a stop before the first step runs nothing", "reset", value(output));

        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        Automations.triggerExplicitActionsForAgent(automationId, step -> asked.incrementAndGet() <= 1);
        assertEquals("a stop after the first step ends it there", "first", awaitValue(output, "first", 2_000L));
        Thread.sleep(200);
        assertEquals("first", value(output));

        Automations.triggerExplicitActionsForAgent(automationId, step -> true);
        assertEquals("second", awaitValue(output, "second", 2_000L));
    }

    @Test
    public void aGroupsBodyIsCheckedAsItRunsAndARefusalAbortsTheWholeChain() throws Exception {
        Assume.assumeTrue("needs automations running", !Automations.isServiceModeDisabled());
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String output = "agent_group_out_" + suffix;
        secondGroupId = "agent-body-" + suffix;
        assertEquals(secondGroupId, ActionGroups.save(secondGroupId, new JSONObject()
                .put("name", "agent body " + suffix)
                .put("actions", new JSONArray().put(setVariable(output, "inside")))));
        automationId = "agent-group-" + suffix;
        assertTrue(Automations.updateAutomation(automationId, new JSONObject()
                .put("triggers", new JSONArray().put(new JSONObject().put("type", "variable")
                        .put("variables", new JSONObject().put("name", "agent_group_" + suffix))))
                .put("conditions", new JSONArray())
                .put("delay", 0)
                .put("actions", new JSONArray()
                        .put(new JSONObject().put("type", "actionGroup")
                                .put("variables", new JSONObject().put("groupId", secondGroupId)))
                        .put(setVariable(output, "after")))
                .put("name", "agent group " + suffix)
                .put("disabled", true)
                .put("manualOnly", true)));
        Automations.updateObservedEdge(SetVariableAction.variableEvent(output), "reset");

        java.util.List<String> asked = new java.util.ArrayList<>();
        Automations.triggerExplicitActionsForAgent(automationId, step -> {
            Object value = step.getVariables() == null ? null : step.getVariables().get("value");
            asked.add(step.getType() + (value == null ? "" : "=" + value));
            return !"inside".equals(value);
        });
        Thread.sleep(200);
        assertEquals("the group's step was asked about as it ran",
                java.util.Arrays.asList("actionGroup", "setVariable=inside"), asked);
        assertEquals("its refusal aborted the outer chain too", "reset", value(output));
    }

    @Test
    public void routesSeeAnAgentRunsStepsAsARemoteCallersAndNothingElse() throws Exception {
        awaitNotBusy("idle");
        assertFalse(AutomationApiHandler.onAgentRun());
        AutomationApiHandler.AgentRun run = runWhenIdle("marked",
                () -> AutomationApiHandler.onAgentRun() ? ControlLogic.RUN_REFUSED_AUTOMATION : "not_marked",
                ANY_STEP, 2_000L);
        assertEquals("skipped", run.state);
        assertEquals("the run's thread is marked", ControlLogic.RUN_REFUSED_AUTOMATION, run.skippedBecause);
        assertFalse(AutomationApiHandler.onAgentRun());
    }

    @Test
    public void anAutomationRunningOnTheQueueMakesAnAgentRunBusy() throws Exception {
        Assume.assumeTrue("needs automations running", !Automations.isServiceModeDisabled());
        awaitNotBusy("idle");
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        automationId = "queue-busy-" + suffix;
        assertTrue(Automations.updateAutomation(automationId, new JSONObject()
                .put("triggers", new JSONArray().put(new JSONObject().put("type", "variable")
                        .put("variables", new JSONObject().put("name", "queue_busy_" + suffix))))
                .put("conditions", new JSONArray())
                .put("delay", 0)
                .put("actions", new JSONArray().put(new JSONObject().put("type", "pause")
                        .put("variables", new JSONObject().put("milliseconds", 1_500))))
                .put("name", "queue busy " + suffix)
                .put("disabled", false)));
        com.overdrive.app.automation.AutomationQueue.addToQueue(automationId, 0);
        boolean sawBusy = false;
        for (int i = 0; i < 100 && !sawBusy; i++) {
            sawBusy = "busy".equals(AutomationApiHandler.runForAgent("agent",
                    () -> ControlLogic.RUN_REFUSED_AUTOMATION, ANY_STEP, 2_000L).state);
            if (!sawBusy) Thread.sleep(10);
        }
        assertTrue("an automation queued or running on the queue makes the agent busy", sawBusy);
        assertEquals("skipped", awaitNotBusy("after-queue").state);
    }

    @Test
    public void anOwnerRunNeverWaitsBehindAnAgentRunAndStopsIt() throws Exception {
        Assume.assumeTrue("needs automations running", !Automations.isServiceModeDisabled());
        awaitNotBusy("idle");
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String output = "agent_owner_out_" + suffix;
        automationId = "agent-long-" + suffix;
        assertTrue(Automations.updateAutomation(automationId, new JSONObject()
                .put("triggers", new JSONArray().put(new JSONObject().put("type", "variable")
                        .put("variables", new JSONObject().put("name", "agent_long_" + suffix))))
                .put("conditions", new JSONArray())
                .put("delay", 0)
                .put("actions", new JSONArray()
                        .put(new JSONObject().put("type", "pause")
                                .put("variables", new JSONObject().put("milliseconds", 10_000)))
                        .put(setVariable(output, "agent")))
                .put("name", "agent long run " + suffix)
                .put("disabled", true)
                .put("manualOnly", true)));
        groupId = "owner-quick-" + suffix;
        assertEquals(groupId, ActionGroups.save(groupId, new JSONObject()
                .put("name", "owner quick run")
                .put("actions", new JSONArray().put(setVariable(output, "owner")))));
        Automations.updateObservedEdge(SetVariableAction.variableEvent(output), "reset");

        assertEquals("started", runWhenIdle(automationId, () -> null, ANY_STEP, 2_000L).state);
        long ownerAt = System.currentTimeMillis();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(AutomationApiHandler.handle("POST", "/api/action-groups/" + groupId + "/run", "", out));
        assertEquals("the owner's run doesn't wait behind the agent's 10 s pause", "owner",
                awaitValue(output, "owner", 3_000L));
        assertTrue(System.currentTimeMillis() - ownerAt < 5_000L);

        Thread.sleep(500);
        assertEquals("the agent's chain stopped at its pause", "owner", value(output));
        AutomationApiHandler.AgentRun next = awaitNotBusy("after-owner");
        assertEquals("skipped", next.state);
        assertTrue("its slot was freed long before the pause would end",
                System.currentTimeMillis() - ownerAt < 8_000L);
    }

    @Test
    public void anyOtherExplicitRunInFlightMakesAnAgentRunBusy() throws Exception {
        Assume.assumeTrue("needs automations running", !Automations.isServiceModeDisabled());
        groupId = "agent-busy-" + UUID.randomUUID().toString().substring(0, 8);
        assertEquals(groupId, ActionGroups.save(groupId, new JSONObject()
                .put("name", "agent busy test")
                .put("actions", new JSONArray().put(new JSONObject()
                        .put("type", "pause")
                        .put("variables", new JSONObject().put("milliseconds", 1_500))))));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(AutomationApiHandler.handle("POST", "/api/action-groups/" + groupId + "/run", "", out));
        assertTrue(new String(out.toByteArray(), StandardCharsets.UTF_8).contains("\"success\":true"));

        assertEquals("busy", AutomationApiHandler.runForAgent("agent", () -> null, ANY_STEP, 50L).state);
        assertEquals("the owner's run ends, then the agent may run", "skipped", awaitNotBusy("agent").state);
    }

    @Test
    public void anOwnersEditSwitchOffOrDeleteRefusesTheAgentRunsNextStep() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        automationId = "agent-edit-" + suffix;
        assertTrue(Automations.updateAutomation(automationId, pauses("agent edit " + suffix, suffix, 2, 0)));

        ControlAutomationPolicy.RunCheck check = new ControlAutomationPolicy.RunCheck(automationId);
        assertNull(check.atStart());
        AutomationAction first = Automations.primaryActionsOf(automationId).get(0);
        assertNull(check.atStep(first));
        assertTrue(Automations.setAutomationMode(automationId, "automatic"));
        assertNull("automatic or manual, it may still run", check.atStep(first));
        assertTrue(Automations.setAutomationMode(automationId, "disabled"));
        assertEquals(ControlAutomationPolicy.SWITCHED_OFF, check.atStep(first));
        assertTrue(Automations.setAutomationMode(automationId, "manual"));
        assertEquals("once refused, the rest of the run is too", ControlAutomationPolicy.SWITCHED_OFF,
                check.atStep(first));

        ControlAutomationPolicy.RunCheck edited = new ControlAutomationPolicy.RunCheck(automationId);
        assertNull(edited.atStart());
        assertTrue(Automations.updateAutomation(automationId, pauses("agent edit " + suffix, suffix, 2, 0)));
        assertEquals("saved again, even unchanged", ControlAutomationPolicy.CHANGED, edited.atStep(first));

        ControlAutomationPolicy.RunCheck deleted = new ControlAutomationPolicy.RunCheck(automationId);
        assertNull(deleted.atStart());
        assertTrue(Automations.deleteAutomation(automationId));
        assertEquals(ControlAutomationPolicy.GONE, deleted.atStep(first));
        assertEquals(ControlAutomationPolicy.GONE, new ControlAutomationPolicy.RunCheck(automationId).atStart());
        assertEquals("no step runs before a start", ControlAutomationPolicy.CHANGED,
                new ControlAutomationPolicy.RunCheck(automationId).atStep(first));
    }

    @Test
    public void anOwnersEditEndsARunningAgentChainAtItsNextStep() throws Exception {
        Assume.assumeTrue("needs automations running", !Automations.isServiceModeDisabled());
        awaitNotBusy("idle");
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        automationId = "agent-edited-" + suffix;
        // Eight 1 s pauses: 8 s when nothing stops it.
        assertTrue(Automations.updateAutomation(automationId, pauses("agent edited " + suffix, suffix, 8, 1_000)));
        ControlAutomationPolicy.RunCheck check = new ControlAutomationPolicy.RunCheck(automationId);
        assertEquals("started",
                runWhenIdle(automationId, check::atStart, check::atStep, 2_000L).state);
        Thread.sleep(300);
        long editedAt = System.currentTimeMillis();
        assertTrue(Automations.updateAutomation(automationId, pauses("agent edited " + suffix, suffix, 8, 1_000)));
        assertEquals("skipped", awaitNotBusy("after-edit").state);
        assertTrue("it ended at its next step, not after all eight pauses",
                System.currentTimeMillis() - editedAt < 4_000L);
    }

    /** A manual-only automation of {@code count} pauses of {@code ms} each, on a trigger nothing sets. */
    private static JSONObject pauses(String name, String suffix, int count, int ms) throws Exception {
        JSONArray actions = new JSONArray();
        for (int i = 0; i < count; i++) {
            actions.put(new JSONObject().put("type", "pause")
                    .put("variables", new JSONObject().put("milliseconds", ms)));
        }
        return new JSONObject()
                .put("triggers", new JSONArray().put(new JSONObject().put("type", "variable")
                        .put("variables", new JSONObject().put("name", "agent_pauses_" + suffix))))
                .put("conditions", new JSONArray())
                .put("delay", 0)
                .put("actions", actions)
                .put("name", name)
                .put("disabled", true)
                .put("manualOnly", true);
    }

    private static JSONObject setVariable(String name, String value) throws Exception {
        return new JSONObject().put("type", "setVariable")
                .put("variables", new JSONObject().put("name", name).put("value", value));
    }

    private static String value(String variable) {
        Value v = Automations.getStateValue(SetVariableAction.variableEvent(variable));
        return v == null ? null : v.toString();
    }

    private static String awaitValue(String variable, String expected, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (expected.equals(value(variable))) return expected;
            Thread.sleep(50);
        }
        return value(variable);
    }

    /** Polls until an agent run is accepted (always refused at start, so nothing runs). */
    /**
     * runForAgent for a call that expects the runners idle: other test classes in this JVM can leave an
     * automation that becomes due at any moment, and busy is the right answer then, so retry (up to 30 s).
     */
    private static AutomationApiHandler.AgentRun runWhenIdle(String id, java.util.function.Supplier<String> atStart,
            java.util.function.Function<com.overdrive.app.automation.AutomationAction, String> atStep, long waitMs)
            throws InterruptedException {
        AutomationApiHandler.AgentRun run = AutomationApiHandler.runForAgent(id, atStart, atStep, waitMs);
        for (int i = 0; i < 3_000 && "busy".equals(run.state); i++) {
            Thread.sleep(10);
            run = AutomationApiHandler.runForAgent(id, atStart, atStep, waitMs);
        }
        return run;
    }

    private static AutomationApiHandler.AgentRun awaitNotBusy(String id) throws InterruptedException {
        AutomationApiHandler.AgentRun run = null;
        // Up to 30 s: CI runners are slow, and a run left over from an earlier test finishes on its own.
        for (int i = 0; i < 3_000; i++) {
            run = AutomationApiHandler.runForAgent(id, () -> ControlLogic.RUN_REFUSED_AUTOMATION, ANY_STEP, 2_000L);
            if (!"busy".equals(run.state)) return run;
            Thread.sleep(10);
        }
        fail("the automation runners were still busy after 30 s (" + id + ")");
        return run;
    }
}
