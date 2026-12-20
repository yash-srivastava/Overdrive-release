package com.overdrive.app.mcp.tools;

import com.overdrive.app.automation.ActionGroups;
import com.overdrive.app.automation.Automation;
import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.automation.Automations;
import com.overdrive.app.mcp.McpArgs;

import org.json.JSONObject;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Whether an agent may run a saved automation. A friendly name can hide an unlock, a window, a
 * power-off or a shell command, and an agent acts on text it was sent, so the walker refuses the
 * WHOLE automation unless every action it can reach (primary list, if bodies, action groups) is on
 * the allowlist. Fail closed: unknown, null, a missing group, a cycle or deep nesting all refuse.
 * Only comfort routines equal to the agent's own tools plus harmless output: climate, seat heat and
 * ventilation, wheel heat, a notification, speech or a sound, a pause, locking and Sentry. Nothing that
 * opens apps or controls media, volume, screens or lights, and no variable write, ambient light switch
 * or instant replay (a saved replay can fire SafeKeep's clip trigger): those fire the owner's
 * automations triggered by them. Runs must also be
 * short, so the owner's later changes can't be outlived: no waits or loops, at most
 * {@link #MAX_PAUSE_MS} of pauses in total (both branches of an if, every use of a group) and at most
 * {@link #MAX_STEPS} steps, counted alike when walked here and by {@link #stepRefusal} as the run goes;
 * {@link RunCheck} also ends a run once the owner edits, switches off or deletes the automation. Pure
 * Java except {@link #agentMayRun(String, JSONObject)}, {@link #liveMode}, {@link #LIVE_GROUPS} and
 * {@link RunCheck}.
 */
public final class ControlAutomationPolicy {

    /** An action group's body by id; null when there is no such group. */
    public interface Groups {
        List<AutomationAction> actionsOf(String groupId);
    }

    static final class Verdict {
        final boolean allowed;
        /** The first action type that isn't allowed, or a reason: too long or big, broken, or gone. */
        final String offendingType;

        private Verdict(boolean allowed, String offendingType) {
            this.allowed = allowed;
            this.offendingType = offendingType;
        }

        static Verdict allowed() {
            return new Verdict(true, null);
        }

        static Verdict refused(String offendingType) {
            return new Verdict(false, offendingType);
        }
    }

    /** Same cap as Automations' run depth; a deeper chain would not run anyway. */
    static final int MAX_DEPTH = 16;
    /** The longest an agent's automation may pause in total. */
    static final long MAX_PAUSE_MS = 15_000L;
    /** {@link Verdict#offendingType} of an automation whose pauses add up to more than that. */
    static final String TOO_LONG = "pauses_over_15s";
    /** The most steps an agent's run may take, walked or as it runs (each use of a group counts again). */
    static final int MAX_STEPS = 500;
    /** {@link Verdict#offendingType} past {@link #MAX_STEPS}. */
    static final String TOO_BIG = "too_many_steps";

    // How the automation is built rather than what a step does (see broken()).
    /** A missing step or one without a type. */
    static final String NO_STEP = "null";
    /** An action group step without a group, or whose group no longer exists. */
    static final String MISSING_GROUP = "missing_group";
    /** A group that runs itself, directly or through another group. */
    static final String CYCLE = "cycle";
    /** Nested deeper than {@link #MAX_DEPTH}. */
    static final String TOO_DEEP = "depth";

    /** No such automation (deleted, or never saved). */
    static final String GONE = "gone";
    /** Fully disabled, so neither its triggers nor Run now run it. */
    static final String SWITCHED_OFF = "switched_off";
    /** Saved again since an agent's run started (an edit replaces its whole step list). */
    static final String CHANGED = "changed";
    /** An id that can't be used in a route path. */
    static final String BAD_ID = "id";

    private static final String TYPE_IF = "if";
    private static final String TYPE_PAUSE = "pause";
    private static final String TYPE_ACTION_GROUP = "actionGroup";

    static final Set<String> ALLOWLIST = ControlLogic.set(
            "setAc", "setAcTemp", "stepAcTemp", "setAcFan", "stepAcFan", "recirculation", "airflow", "maxCool",
            "ventMode", "acAuto", "frontDefrost", "rearDefrost",
            "seat", "steeringHeat",
            "notification", "speak", "playAudio", "stopAudio",
            "pause",
            "lock", "surveillance");

    private ControlAutomationPolicy() {}

    /**
     * Whether run_automation would run this automation for an agent: it isn't fully disabled, its id fits
     * a route path, and every action it can reach is allowed. The owner's Face ID / fingerprint lock and a
     * Service Mode pause refuse every run, so they aren't part of the answer. For get_automations.
     *
     * @param stored the automation's entry in {@code Automations.toJson()}; null = no such automation
     */
    public static boolean agentMayRun(String automationId, JSONObject stored) {
        if (automationId == null || stored == null) return false;
        return agentMayRun(automationId, modeOf(stored), Automations.primaryActionsOf(automationId), LIVE_GROUPS);
    }

    /** {@link #agentMayRun(String, JSONObject)} from its parts; pure. */
    public static boolean agentMayRun(String automationId, String mode, List<AutomationAction> primary,
                                      Groups groups) {
        return startRefusal(automationId, mode, primary, groups) == null;
    }

    /** Why an agent may not start this automation as saved (null = it may); pure. */
    static String startRefusal(String automationId, String mode, List<AutomationAction> primary, Groups groups) {
        if (!McpArgs.isSafeId(automationId)) return BAD_ID;
        if (primary == null) return GONE;
        if (!runnableMode(mode)) return SWITCHED_OFF;
        Verdict verdict = check(primary, groups);
        return verdict.allowed ? null : verdict.offendingType;
    }

    /**
     * Whether a running agent's automation is still the one it started (null = it is): an edit saves a new
     * step list (a new object, even when unchanged) and a delete leaves none; switching it off ends it too,
     * manual and automatic both still run. Pure.
     */
    static String changedSinceStart(List<AutomationAction> started, List<AutomationAction> now, String modeNow) {
        if (now == null) return GONE;
        if (started == null || now != started) return CHANGED;
        return runnableMode(modeNow) ? null : SWITCHED_OFF;
    }

    /** Whether a refusal is for how the automation is built (broken or nested too deeply), not a step. */
    static boolean broken(String offendingType) {
        return NO_STEP.equals(offendingType) || MISSING_GROUP.equals(offendingType)
                || CYCLE.equals(offendingType) || TOO_DEEP.equals(offendingType);
    }

    /** Action groups as the engine reads them when a group step runs. */
    static final Groups LIVE_GROUPS =
            groupId -> ActionGroups.exists(groupId) ? ActionGroups.getActions(groupId) : null;

    /** The saved automation's mode now, without building its JSON: disabled also when there is none. */
    static String liveMode(String automationId) {
        if (automationId == null) return Automation.MODE_DISABLED;
        if (Automations.isAutomaticallyEnabled(automationId)) return Automation.MODE_AUTOMATIC;
        return Automations.isManualOnly(automationId) ? Automation.MODE_MANUAL : Automation.MODE_DISABLED;
    }

    /**
     * One agent run's checks, asked on its runner thread only: {@link #atStart} right before the run checks the
     * automation as saved now and keeps its step list; {@link #atStep} before each step then refuses once the
     * owner has edited, switched off or deleted it, or as {@link #stepRefusal} says. Once refused, always.
     */
    static final class RunCheck {
        private final String automationId;
        // Pause milliseconds and steps so far.
        private final long[] tally = new long[2];
        private List<AutomationAction> started;
        private String refused;

        RunCheck(String automationId) {
            this.automationId = automationId;
        }

        /** Null when the run may start; else why not. */
        String atStart() {
            if (refused != null) return refused;
            List<AutomationAction> primary = Automations.primaryActionsOf(automationId);
            refused = startRefusal(automationId, liveMode(automationId), primary, LIVE_GROUPS);
            if (refused == null) started = primary;
            return refused;
        }

        /** Null when this step may run; else why not (also before a successful {@link #atStart}). */
        String atStep(AutomationAction step) {
            if (refused != null) return refused;
            if (started == null) return refused = CHANGED;
            refused = changedSinceStart(started, Automations.primaryActionsOf(automationId), liveMode(automationId));
            if (refused == null) refused = stepRefusal(step, tally);
            return refused;
        }
    }

    /** {@code automatic}, {@code manual} or {@code disabled} from an {@code Automations.toJson()} entry. */
    public static String modeOf(JSONObject stored) {
        if (stored == null) return Automation.MODE_DISABLED;
        if (!stored.optBoolean("disabled", false)) return Automation.MODE_AUTOMATIC;
        return stored.optBoolean("manualOnly", false) ? Automation.MODE_MANUAL : Automation.MODE_DISABLED;
    }

    /** Run now takes automatic and manual-only automations; a fully disabled one (or no mode) never runs. */
    static boolean runnableMode(String mode) {
        return Automation.MODE_AUTOMATIC.equals(mode) || Automation.MODE_MANUAL.equals(mode);
    }

    /** {@code primary} null (no such automation) refuses. */
    static Verdict check(List<AutomationAction> primary, Groups groups) {
        if (primary == null) return Verdict.refused(GONE);
        return walk(primary, groups, new HashSet<String>(), 0, new long[2]);
    }

    /**
     * An agent's step right before it runs (the engine asks about every step, if and group bodies
     * included): null when it may run, else why not. if and actionGroup pass as containers, their bodies
     * being checked as their steps run. {@code run} is this run's tally: {@code run[0]} pause milliseconds,
     * {@code run[1]} steps; each call counts one step, and a pause adds its length.
     */
    public static String stepRefusal(AutomationAction step, long[] run) {
        if (++run[1] > MAX_STEPS) return TOO_BIG;
        if (step == null || step.getType() == null) return NO_STEP;
        String type = step.getType();
        if (TYPE_IF.equals(type) || TYPE_ACTION_GROUP.equals(type)) return null;
        if (!ALLOWLIST.contains(type)) return type;
        if (TYPE_PAUSE.equals(type)) {
            run[0] += pauseMs(step);
            if (run[0] > MAX_PAUSE_MS) return TOO_LONG;
        }
        return null;
    }

    /** A pause step's milliseconds as PauseAction reads them, never negative; anything unreadable is 0. */
    static long pauseMs(AutomationAction action) {
        Map<String, Object> variables = action.getVariables();
        Object raw = variables == null ? null : variables.get("milliseconds");
        long ms = 0L;
        if (raw instanceof Number) {
            ms = ((Number) raw).longValue();
        } else if (raw != null) {
            try {
                ms = Long.parseLong(raw.toString().trim());
            } catch (NumberFormatException ignored) {
                ms = 0L;
            }
        }
        return Math.max(0L, ms);
    }

    /** {@code walked[0]} = pause milliseconds so far, {@code walked[1]} = steps visited so far. */
    private static Verdict walk(List<AutomationAction> actions, Groups groups, Set<String> visiting, int depth,
                                long[] walked) {
        if (depth > MAX_DEPTH) return Verdict.refused(TOO_DEEP);
        if (actions == null) return Verdict.allowed();
        for (AutomationAction action : actions) {
            String type = action == null ? null : action.getType();
            if (TYPE_IF.equals(type) || TYPE_ACTION_GROUP.equals(type)) {
                // Containers count as a step here; stepRefusal counts every other one.
                if (++walked[1] > MAX_STEPS) return Verdict.refused(TOO_BIG);
            }
            if (TYPE_IF.equals(type)) {
                Verdict body = walk(action.getChildActions(), groups, visiting, depth + 1, walked);
                if (!body.allowed) return body;
                Verdict otherwise = walk(action.getElseChildActions(), groups, visiting, depth + 1, walked);
                if (!otherwise.allowed) return otherwise;
                continue;
            }
            if (TYPE_ACTION_GROUP.equals(type)) {
                Verdict group = walkGroup(action, groups, visiting, depth + 1, walked);
                if (!group.allowed) return group;
                continue;
            }
            String refusal = stepRefusal(action, walked);
            if (refusal != null) return Verdict.refused(refusal);
        }
        return Verdict.allowed();
    }

    private static Verdict walkGroup(AutomationAction action, Groups groups, Set<String> visiting, int depth,
                                     long[] walked) {
        Map<String, Object> variables = action.getVariables();
        Object raw = variables == null ? null : variables.get("groupId");
        String groupId = raw == null ? "" : raw.toString().trim();
        if (groupId.isEmpty() || groups == null) return Verdict.refused(MISSING_GROUP);
        if (!visiting.add(groupId)) return Verdict.refused(CYCLE);
        try {
            List<AutomationAction> body = groups.actionsOf(groupId);
            if (body == null) return Verdict.refused(MISSING_GROUP);
            return walk(body, groups, visiting, depth, walked);
        } finally {
            // A group may appear twice in sequence; only re-entry on the current path is a cycle.
            visiting.remove(groupId);
        }
    }
}
