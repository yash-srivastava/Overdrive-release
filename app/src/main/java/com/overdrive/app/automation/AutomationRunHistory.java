package com.overdrive.app.automation;

import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The recent runs of each automation, for the card's "Last run" box and its History view: when a
 * run started, what started it, how it ended, and which step failed and why. Kept in memory and in
 * a small JSON file beside the automation config, so it survives a daemon restart.
 *
 * <p>Separate from {@link AutomationExecutionHistory}, the global diagnostic ring the assistant
 * reads: that ring is shared by every rule and by the signal pollers, so one chatty rule pushes the
 * others out, and it is never written to disk. This store keeps {@link #MAX_ENTRIES} per automation.
 *
 * <p>Privacy: only ids, codes, times and the actions' own failure messages are kept, never an
 * action's parameter values, and messages pass through {@link #sanitizeMessage}. The file is not
 * part of the automation export, the config backup or community sharing.
 */
public final class AutomationRunHistory {
    private static final DaemonLogger logger = DaemonLogger.getInstance("AutomationRunHistory");

    static final String FILE_NAME = "run-history.json";
    static final int MAX_ENTRIES = 20;
    /** Not-run entries (conditions not met, skipped) may take at most this many of the slots. */
    static final int MAX_NOT_RUN_ENTRIES = 5;
    static final int MAX_STEPS = 12;
    static final int MAX_AUTOMATIONS = 100;
    static final int MAX_MESSAGE_LENGTH = 200;
    static final int MAX_FILE_BYTES = 256 * 1024;
    static final int MAX_LOAD_BYTES = 1024 * 1024;
    /** A started or finished run is written this soon; later changes share the same write. */
    static final long RUN_WRITE_DELAY_MS = 10_000L;
    /** Repeat counters and step results alone wait this long: one write per window at most. */
    static final long REPEAT_WRITE_DELAY_MS = 5 * 60_000L;

    static final String SOURCE_TRIGGER = "trigger";
    static final String SOURCE_STEERING_KEY = "steering_key";
    public static final String SOURCE_TEST = "test";
    public static final String SOURCE_MANUAL = "manual";
    public static final String SOURCE_ASSISTANT = "assistant";
    public static final String SOURCE_AGENT = "agent";

    static final String RUNNING = "running";
    static final String DEFERRED = "deferred";
    static final String COMPLETED = "completed";
    static final String FAILED = "failed";
    static final String ABORTED = "aborted";
    static final String INTERRUPTED = "interrupted";
    static final String CONDITIONS_NOT_MET = "conditions_not_met";
    static final String SKIPPED = "skipped";

    static final String STEP_OK = "ok";
    static final String STEP_FAILED = "failed";
    static final String STEP_ABORTED = "aborted";
    static final String STEP_SKIPPED = "skipped";
    static final String STEP_PENDING = "pending";

    /** Runs a write later; the daemon uses one background thread, tests run tasks by hand. */
    interface Scheduler {
        void schedule(Runnable task, long delayMs);
    }

    private static volatile AutomationRunHistory instance;

    private final File file;
    private final File scratch;
    private final Scheduler scheduler;
    private final Predicate<String> known;
    private final Object writeLock = new Object();
    private final Map<String, LinkedList<Entry>> byId = new HashMap<>();
    // What enqueued the next run of an automation: {source, trigger type}. Memory only.
    private final Map<String, String[]> pendingSources = new HashMap<>();
    private boolean loaded;
    private boolean dirty;
    private long writeDueAtMs = Long.MAX_VALUE;

    AutomationRunHistory(File file, Scheduler scheduler, Predicate<String> known) {
        this.file = file;
        this.scratch = new File(file.getParentFile(), file.getName() + ".tmp");
        this.scheduler = scheduler != null ? scheduler : new DaemonScheduler();
        this.known = known;
    }

    /** The daemon's store, next to the automation config. */
    static AutomationRunHistory get() {
        AutomationRunHistory h = instance;
        if (h != null) return h;
        // Outside the lock: this may wait for the engine's class initialization.
        File home = Automations.home();
        synchronized (AutomationRunHistory.class) {
            if (instance == null) {
                instance = new AutomationRunHistory(new File(home, FILE_NAME), null, Automations::exists);
            }
            return instance;
        }
    }

    // ── Read API for AutomationApiHandler ──────────────────────────────────────

    /**
     * Adds {@code lastRun} (the newest run) and {@code lastCheck} (a newer trigger that did not run
     * the actions) to each automation of an {@code id → automation} map. For the list response only.
     */
    public static void attachSummaries(JSONObject automationsById) {
        if (automationsById == null || automationsById.length() == 0) return;
        get().putSummaries(automationsById);
    }

    /** The newest {@code limit} entries of {@code id}, newest first, with their steps. */
    public static JSONArray historyJson(String id, int limit) {
        return get().history(id, limit);
    }

    /** Writes pending changes now; a no-op when the store was never used (daemon shutdown). */
    public static void flushIfLoaded() {
        AutomationRunHistory h = instance;
        if (h != null) h.flush();
    }

    // ── Recording ──────────────────────────────────────────────────────────────

    /** Remember what enqueued the next run of {@code id}; the run takes it when it starts. */
    synchronized void notePending(String id, String source, String trigger) {
        if (!recordable(id)) return;
        pendingSources.put(id, new String[] {safeId(source), safeId(trigger)});
    }

    /** What enqueued this run as {source, trigger}, or null when nothing was noted. */
    synchronized String[] takePending(String id) {
        return id == null ? null : pendingSources.remove(id);
    }

    synchronized void clearPending(String id) {
        if (id != null) pendingSources.remove(id);
    }

    /**
     * Start recording a run of {@code id} that executes {@code plan}, its top-level actions. The
     * entry shows as running at once. Null for a feature's own automation, which has no card.
     */
    synchronized Run beginRun(String id, String source, String trigger, boolean elseBranch,
                              List<AutomationAction> plan) {
        if (!recordable(id)) return null;
        ensureLoaded();
        Entry entry = new Entry();
        entry.at = System.currentTimeMillis();
        entry.status = RUNNING;
        entry.source = sourceOrTrigger(source);
        entry.trigger = safeId(trigger);
        entry.elseBranch = elseBranch;
        int size = plan == null ? 0 : plan.size();
        entry.planTypes = new String[size];
        entry.steps = new Step[size];
        AutomationAction[] actions = new AutomationAction[size];
        for (int i = 0; i < size; i++) {
            actions[i] = plan.get(i);
            entry.planTypes[i] = actions[i] == null ? "unknown" : safeType(actions[i].getType());
        }
        add(id, entry);
        markDirty(RUN_WRITE_DELAY_MS);
        return new Run(entry, actions);
    }

    /**
     * Record a trigger or request that did not run the actions. A repeat of an entry since the
     * newest run (same outcome, source, trigger and reason) only bumps its count and last time.
     */
    synchronized void recordNotRun(String id, String status, String source, String trigger,
                                   String reason) {
        if (!recordable(id)) return;
        ensureLoaded();
        String safeSource = sourceOrTrigger(source);
        String safeTrigger = safeId(trigger);
        String safeReason = reasonCode(reason);
        long now = System.currentTimeMillis();
        LinkedList<Entry> entries = byId.get(id);
        if (entries != null) {
            // Merge with the same outcome anywhere since the newest run, not only the newest
            // entry: two busy triggers that alternate then keep one row each instead of a new
            // row (and a write) per alternation. The merged row moves to the top.
            for (Iterator<Entry> it = entries.iterator(); it.hasNext(); ) {
                Entry e = it.next();
                if (e.isRun()) break;
                if (eq(e.status, status) && eq(e.source, safeSource)
                        && eq(e.trigger, safeTrigger) && eq(e.reason, safeReason)) {
                    if (e.count < Integer.MAX_VALUE) e.count++;
                    e.lastAt = Math.max(e.lastAt, now);
                    if (entries.getFirst() != e) {
                        it.remove();
                        entries.addFirst(e);
                    }
                    markDirty(REPEAT_WRITE_DELAY_MS);
                    return;
                }
            }
        }
        Entry entry = new Entry();
        entry.at = now;
        entry.lastAt = now;
        entry.status = status;
        entry.source = safeSource;
        entry.trigger = safeTrigger;
        entry.reason = safeReason;
        add(id, entry);
        markDirty(RUN_WRITE_DELAY_MS);
    }

    /** Forget {@code id}: the automation was deleted. */
    synchronized void remove(String id) {
        if (id == null) return;
        pendingSources.remove(id);
        ensureLoaded();
        if (byId.remove(id) != null) markDirty(RUN_WRITE_DELAY_MS);
    }

    /** Keep only these ids: an import replaced the automation set. */
    synchronized void retainOnly(Collection<String> ids) {
        Set<String> keep = new HashSet<>(ids);
        pendingSources.keySet().retainAll(keep);
        ensureLoaded();
        if (byId.keySet().retainAll(keep)) markDirty(RUN_WRITE_DELAY_MS);
    }

    // ── Reading ────────────────────────────────────────────────────────────────

    synchronized void putSummaries(JSONObject automationsById) {
        ensureLoaded();
        Iterator<String> ids = automationsById.keys();
        while (ids.hasNext()) {
            String id = ids.next();
            LinkedList<Entry> entries = byId.get(id);
            JSONObject automation = automationsById.optJSONObject(id);
            if (entries == null || entries.isEmpty() || automation == null) continue;
            Entry lastRun = null;
            Entry lastCheck = null;
            for (Entry e : entries) {
                if (e.isRun()) {
                    lastRun = e;
                    break;
                }
                if (lastCheck == null) lastCheck = e;
            }
            try {
                if (lastRun != null) automation.put("lastRun", lastRun.toJson(false));
                if (lastCheck != null) automation.put("lastCheck", lastCheck.toJson(false));
            } catch (Exception ignored) {
                // JSONObject.put only throws on a null key.
            }
        }
    }

    synchronized JSONArray history(String id, int limit) {
        JSONArray out = new JSONArray();
        if (id == null) return out;
        ensureLoaded();
        LinkedList<Entry> entries = byId.get(id);
        if (entries == null) return out;
        int max = Math.max(1, Math.min(MAX_ENTRIES, limit));
        for (Entry e : entries) {
            if (out.length() >= max) break;
            out.put(e.toJson(true));
        }
        return out;
    }

    // ── Persistence ────────────────────────────────────────────────────────────

    /** Write the current state if anything changed since the last write. */
    void flush() {
        synchronized (writeLock) {
            byte[] bytes;
            synchronized (this) {
                writeDueAtMs = Long.MAX_VALUE;
                if (!dirty) return;
                bytes = serialize();
                dirty = false;
            }
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory()) dir.mkdirs();
            // No backup copy: unlike the automation config, the history is disposable.
            boolean saved = AutomationStoreFiles.save(scratch, file, null, bytes,
                    live -> false, "automation run history", logger::warn);
            if (!saved) {
                synchronized (this) {
                    // Retry later, never in a loop (a full or read-only filesystem).
                    markDirty(REPEAT_WRITE_DELAY_MS);
                }
            }
        }
    }

    /** Caller holds the lock. Schedules one write {@code delayMs} from now unless one is due sooner. */
    private void markDirty(long delayMs) {
        dirty = true;
        long due = System.currentTimeMillis() + delayMs;
        if (due >= writeDueAtMs) return;
        writeDueAtMs = due;
        try {
            scheduler.schedule(this::flush, delayMs);
        } catch (Throwable t) {
            // No writer thread (shutting down): keep the change in memory for the next write.
            writeDueAtMs = Long.MAX_VALUE;
            logger.warn("Run history write could not be scheduled: " + t.getClass().getSimpleName());
        }
    }

    /** Caller holds the lock. Bounded: drops steps, then older entries, until the file fits. */
    private byte[] serialize() {
        // {entries kept per automation, of which the newest N keep their steps}
        int[][] levels = {{MAX_ENTRIES, MAX_ENTRIES}, {MAX_ENTRIES, 1}, {5, 0}, {1, 0}};
        byte[] bytes = null;
        for (int[] level : levels) {
            try {
                JSONObject runs = new JSONObject();
                for (Map.Entry<String, LinkedList<Entry>> e : byId.entrySet()) {
                    JSONArray arr = new JSONArray();
                    for (Entry entry : e.getValue()) {
                        if (arr.length() >= level[0]) break;
                        arr.put(entry.toJson(arr.length() < level[1]));
                    }
                    runs.put(e.getKey(), arr);
                }
                bytes = new JSONObject().put("version", 1).put("runs", runs).toString()
                        .getBytes(StandardCharsets.UTF_8);
            } catch (Exception e) {
                bytes = "{\"version\":1,\"runs\":{}}".getBytes(StandardCharsets.UTF_8);
            }
            if (bytes.length <= MAX_FILE_BYTES) break;
        }
        return bytes;
    }

    /** Caller holds the lock. A missing, oversized or unreadable file starts an empty history. */
    private void ensureLoaded() {
        if (loaded) return;
        loaded = true;
        if (!file.isFile()) return;
        try {
            if (file.length() > MAX_LOAD_BYTES) {
                logger.warn("Run history file is too large; starting a new one");
                return;
            }
            JSONObject runs = new JSONObject(new String(Files.readAllBytes(file.toPath()),
                    StandardCharsets.UTF_8)).optJSONObject("runs");
            if (runs == null) return;
            Map<String, LinkedList<Entry>> parsed = new HashMap<>();
            boolean anyKnown = false;
            Iterator<String> ids = runs.keys();
            while (ids.hasNext()) {
                String id = ids.next();
                JSONArray arr = runs.optJSONArray(id);
                if (!recordable(id) || arr == null) continue;
                LinkedList<Entry> entries = new LinkedList<>();
                for (int i = 0; i < arr.length() && entries.size() < MAX_ENTRIES; i++) {
                    Entry entry = Entry.fromJson(arr.optJSONObject(i));
                    if (entry != null) entries.add(entry);
                }
                if (entries.isEmpty()) continue;
                parsed.put(id, entries);
                if (known != null && known.test(id)) anyKnown = true;
            }
            // Drop automations deleted while a write was pending, unless none is known at all:
            // an unreadable automation config must not take the history with it.
            if (anyKnown) parsed.keySet().removeIf(id -> !known.test(id));
            while (parsed.size() > MAX_AUTOMATIONS) parsed.remove(oldestId(parsed, null));
            byId.putAll(parsed);
        } catch (Throwable t) {
            byId.clear();
            logger.warn("Run history file is unreadable (" + t.getClass().getSimpleName()
                    + "); starting a new one");
        }
    }

    /** Caller holds the lock. Newest first, trimmed to the caps. */
    private void add(String id, Entry entry) {
        LinkedList<Entry> entries = byId.get(id);
        boolean newId = entries == null;
        if (newId) {
            entries = new LinkedList<>();
            byId.put(id, entries);
        }
        entries.addFirst(entry);
        if (!entry.isRun()) {
            int notRun = 0;
            for (Entry e : entries) if (!e.isRun()) notRun++;
            if (notRun > MAX_NOT_RUN_ENTRIES) {
                Iterator<Entry> oldestFirst = entries.descendingIterator();
                while (oldestFirst.hasNext()) {
                    if (!oldestFirst.next().isRun()) {
                        oldestFirst.remove();
                        break;
                    }
                }
            }
        }
        while (entries.size() > MAX_ENTRIES) entries.removeLast();
        // Too many automations: drop the one whose newest entry is oldest (never this one).
        while (newId && byId.size() > MAX_AUTOMATIONS) {
            String oldest = oldestId(byId, id);
            if (oldest == null) break;
            byId.remove(oldest);
        }
    }

    private static String oldestId(Map<String, LinkedList<Entry>> map, String except) {
        String oldest = null;
        long oldestAt = Long.MAX_VALUE;
        for (Map.Entry<String, LinkedList<Entry>> e : map.entrySet()) {
            if (e.getKey().equals(except)) continue;
            long at = e.getValue().isEmpty() ? 0L : e.getValue().getFirst().latest();
            if (at < oldestAt) {
                oldestAt = at;
                oldest = e.getKey();
            }
        }
        return oldest;
    }

    private static boolean recordable(String id) {
        return id != null && !id.isEmpty() && id.length() <= 200
                && !FeatureAutomations.isFeatureId(id);
    }

    private static String sourceOrTrigger(String source) {
        String id = safeId(source);
        return id == null ? SOURCE_TRIGGER : id;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    // ── One run in progress ────────────────────────────────────────────────────

    /**
     * The run being recorded on the executing thread. Top-level steps are matched to the plan by
     * identity, so a queued run that yields and resumes fills in the same entry. A nested action's
     * failure is reported on the top-level step that contains it.
     */
    final class Run {
        private final Entry entry;
        private final AutomationAction[] plan;
        private final long startedNanos = System.nanoTime();
        private AutomationAction currentTop;
        // The first nested problem inside currentTop: {action type, step status, reason, message}.
        private String[] nestedProblem;
        private Throwable lastThrown;
        private boolean finished;

        private Run(Entry entry, AutomationAction[] plan) {
            this.entry = entry;
            this.plan = plan;
        }

        /** A top-level action is about to run (again, when a queued run resumes it). */
        void beginStep(AutomationAction top) {
            synchronized (AutomationRunHistory.this) {
                if (top != currentTop) {
                    currentTop = top;
                    nestedProblem = null;
                }
            }
        }

        /**
         * An action returned. {@code note} is what it reported through
         * {@link Automations#noteActionFailure}, {reason code, message}, or null. {@code unfinished}:
         * the step yielded, or failed only because the run was interrupted and will be retried, so
         * it is recorded when it really ends.
         */
        void stepReturned(boolean top, AutomationAction action, boolean ok, boolean unfinished,
                          boolean aborted, String[] note) {
            if (action == null || unfinished) return;
            synchronized (AutomationRunHistory.this) {
                if (finished) return;
                String type = safeType(action.getType());
                String reason = note == null ? null : reasonCode(note[0]);
                String message = note == null ? null : sanitizeMessage(note[1]);
                if (!ok) noteProblem(type, reason == null ? FAILED : reason, message, false);
                else if (aborted && reason != null) noteProblem(type, reason, message, true);
                if (!top) {
                    if (nestedProblem == null && (!ok || (aborted && reason != null))) {
                        nestedProblem = new String[] {type, ok ? STEP_ABORTED : STEP_FAILED,
                                reason == null ? FAILED : reason, message};
                    }
                    return;
                }
                Step step = new Step();
                if (!ok && note != null) {
                    step.status = STEP_FAILED;
                    step.reason = reason == null ? FAILED : reason;
                    step.message = message;
                } else if (!ok || (nestedProblem != null && STEP_FAILED.equals(nestedProblem[1]))) {
                    step.status = STEP_FAILED;
                    copyNested(step, type);
                    if (step.reason == null) step.reason = FAILED;
                } else if (aborted) {
                    step.status = STEP_ABORTED;
                    if (reason != null) {
                        step.reason = reason;
                        step.message = message;
                    } else {
                        copyNested(step, type);
                    }
                    if (step.reason == null) step.reason = entry.reason;
                } else {
                    step.status = STEP_OK;
                }
                put(action, step);
                markDirty(REPEAT_WRITE_DELAY_MS);
            }
        }

        /** An action threw. The throw unwinds every level, so the innermost action is kept. */
        void stepThrew(boolean top, AutomationAction action, Throwable failure) {
            if (action == null) return;
            synchronized (AutomationRunHistory.this) {
                if (finished) return;
                String type = safeType(action.getType());
                String name = failure == null ? null : failure.getClass().getSimpleName();
                if (failure != lastThrown) {
                    lastThrown = failure;
                    noteProblem(type, "threw", name, false);
                    if (!top && nestedProblem == null) {
                        nestedProblem = new String[] {type, STEP_FAILED, "threw", name};
                    }
                }
                if (!top) return;
                Step step = new Step();
                step.status = STEP_FAILED;
                copyNested(step, type);
                if (step.reason == null) {
                    step.reason = "threw";
                    step.message = name;
                }
                put(action, step);
                markDirty(REPEAT_WRITE_DELAY_MS);
            }
        }

        /** The chain stopped before its next step: Service Mode, a changed rule, a refused step. */
        void stopped(String reason) {
            synchronized (AutomationRunHistory.this) {
                if (!finished && entry.reason == null) entry.reason = reasonCode(reason);
            }
        }

        /** A queued run yielded (a wait or a pause) and resumes later. Memory only. */
        void deferred() {
            setStatus(DEFERRED);
        }

        /** A queued attempt was interrupted; the queue may still resume it. Memory only. */
        void interrupted() {
            setStatus(INTERRUPTED);
        }

        /** A queued attempt starts (again). Memory only. */
        void resumed() {
            setStatus(RUNNING);
        }

        /** The run ended. Any failed action makes it {@code failed}, whatever {@code status} says. */
        void finish(String status) {
            synchronized (AutomationRunHistory.this) {
                if (finished) return;
                finished = true;
                boolean anyFailed = entry.failedAction != null && !entry.stoppedOnly;
                for (Step step : entry.steps) {
                    if (step != null && STEP_FAILED.equals(step.status)) anyFailed = true;
                }
                entry.status = anyFailed ? FAILED : status;
                entry.durationMs = elapsedMs();
                entry.finished = true;
                markDirty(RUN_WRITE_DELAY_MS);
            }
        }

        private void setStatus(String status) {
            synchronized (AutomationRunHistory.this) {
                if (finished) return;
                entry.status = status;
                entry.durationMs = elapsedMs();
            }
        }

        private long elapsedMs() {
            return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
        }

        // The first failure wins; a stop (a wait that timed out) only fills an empty slot.
        private void noteProblem(String type, String reason, String message, boolean stopOnly) {
            if (entry.failedAction != null && (stopOnly || !entry.stoppedOnly)) return;
            entry.failedAction = type;
            entry.reason = reason;
            entry.message = message;
            entry.stoppedOnly = stopOnly;
        }

        private void copyNested(Step step, String ownType) {
            if (nestedProblem == null) return;
            if (!ownType.equals(nestedProblem[0])) step.failedAction = nestedProblem[0];
            step.reason = nestedProblem[2];
            step.message = nestedProblem[3];
        }

        private void put(AutomationAction action, Step step) {
            for (int i = 0; i < plan.length; i++) {
                if (plan[i] == action) {
                    entry.steps[i] = step;
                    return;
                }
            }
        }
    }

    // ── Stored shapes ──────────────────────────────────────────────────────────

    static final class Step {
        String status;
        String reason;
        String message;
        String failedAction;
    }

    static final class Entry {
        long at;
        long lastAt;
        int count = 1;
        String status;
        String source;
        String trigger;
        boolean elseBranch;
        long durationMs = -1L;
        String failedAction;
        String reason;
        String message;
        // A run has a plan (possibly empty); a not-run entry has none.
        String[] planTypes;
        Step[] steps;
        int moreSteps;
        boolean finished;
        // failedAction names where the chain stopped, not an action that failed.
        boolean stoppedOnly;

        boolean isRun() {
            return planTypes != null;
        }

        long latest() {
            return Math.max(at, lastAt);
        }

        JSONObject toJson(boolean withSteps) {
            JSONObject json = new JSONObject();
            try {
                json.put("at", at);
                json.put("status", status);
                json.put("source", source);
                if (trigger != null) json.put("trigger", trigger);
                if (failedAction != null) json.put("failedAction", failedAction);
                if (reason != null) json.put("reason", reason);
                if (message != null) json.put("message", message);
                if (!isRun()) {
                    json.put("count", count);
                    json.put("lastAt", lastAt);
                    return json;
                }
                json.put("run", true);
                if (elseBranch) json.put("branch", "else");
                if (durationMs >= 0) json.put("durationMs", durationMs);
                if (!withSteps) return json;
                int shown = Math.min(planTypes.length, MAX_STEPS);
                int more = planTypes.length - shown + moreSteps;
                if (more > 0) json.put("moreSteps", more);
                JSONArray arr = new JSONArray();
                for (int i = 0; i < shown; i++) {
                    Step step = i < steps.length ? steps[i] : null;
                    JSONObject s = new JSONObject();
                    s.put("type", planTypes[i]);
                    if (step == null) {
                        s.put("status", finished ? STEP_SKIPPED : STEP_PENDING);
                    } else {
                        s.put("status", step.status);
                        if (step.failedAction != null) s.put("failedAction", step.failedAction);
                        if (step.reason != null) s.put("reason", step.reason);
                        if (step.message != null) s.put("message", step.message);
                    }
                    arr.put(s);
                }
                json.put("steps", arr);
            } catch (Exception ignored) {
                // JSONObject.put only throws on a null key.
            }
            return json;
        }

        /** A stored entry, revalidated; null when it is not one. */
        static Entry fromJson(JSONObject json) {
            if (json == null) return null;
            Entry e = new Entry();
            e.at = json.optLong("at", 0L);
            e.status = safeId(json.optString("status", ""));
            if (e.at <= 0L || e.status == null) return null;
            e.source = sourceOrTrigger(json.optString("source", ""));
            e.trigger = safeId(json.optString("trigger", ""));
            e.failedAction = safeId(json.optString("failedAction", ""));
            e.reason = reasonCode(json.optString("reason", ""));
            e.message = sanitizeMessage(json.optString("message", ""));
            if (!json.optBoolean("run", false)) {
                e.count = Math.max(1, json.optInt("count", 1));
                e.lastAt = Math.max(e.at, json.optLong("lastAt", e.at));
                return e;
            }
            e.elseBranch = "else".equals(json.optString("branch", ""));
            e.durationMs = json.optLong("durationMs", -1L);
            JSONArray steps = json.optJSONArray("steps");
            int shown = steps == null ? 0 : Math.min(steps.length(), MAX_STEPS);
            e.planTypes = new String[shown];
            e.steps = new Step[shown];
            for (int i = 0; i < shown; i++) {
                JSONObject s = steps.optJSONObject(i);
                String type = s == null ? null : safeId(s.optString("type", ""));
                e.planTypes[i] = type == null ? "unknown" : type;
                String status = s == null ? null : safeId(s.optString("status", ""));
                if (status == null || STEP_PENDING.equals(status)) continue;
                Step step = new Step();
                step.status = status;
                step.failedAction = safeId(s.optString("failedAction", ""));
                step.reason = reasonCode(s.optString("reason", ""));
                step.message = sanitizeMessage(s.optString("message", ""));
                e.steps[i] = step;
            }
            e.moreSteps = Math.max(0, json.optInt("moreSteps", 0));
            e.finished = true;
            // A run still in progress when the daemon stopped never finished.
            if (RUNNING.equals(e.status) || DEFERRED.equals(e.status)) {
                e.status = INTERRUPTED;
                if (e.reason == null) e.reason = "restarted";
            }
            return e;
        }
    }

    // ── Sanitizing ─────────────────────────────────────────────────────────────

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final Pattern CODE = Pattern.compile("[a-z][a-z0-9_]{0,39}");

    /** A schema id (trigger or action type, status, source), or null when it is not one. */
    static String safeId(String value) {
        return value != null && ID.matcher(value).matches() ? value : null;
    }

    private static String safeType(String value) {
        String id = safeId(value);
        return id == null ? "unknown" : id;
    }

    /** A reason code in lower snake case, or null. */
    static String reasonCode(String value) {
        if (value == null) return null;
        String code = value.trim().toLowerCase(Locale.ROOT);
        return CODE.matcher(code).matches() ? code : null;
    }

    private static final String MASK = "\u2026";
    private static final Pattern URL = Pattern.compile("(?i)\\b[a-z][a-z0-9+.-]*://\\S+|\\bwww\\.\\S+");
    private static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+");
    // Straight, curly and angle quotes, and backticks. A straight single quote needs a non-word
    // character before it, so the apostrophe in "couldn't" is left alone.
    private static final Pattern QUOTED = Pattern.compile("\"[^\"]{0,200}\""
            + "|(?<!\\w)'[^'\\s][^']{0,200}'(?!\\w)"
            + "|\u201C[^\u201D]{0,200}\u201D|\u2018[^\u2019]{0,200}\u2019"
            + "|\u00AB[^\u00BB]{0,200}\u00BB|`[^`]{0,200}`");
    private static final Pattern KEY_VALUE = Pattern.compile("\\b([A-Za-z_][\\w-]{0,30})=\\S+");
    private static final Pattern PATH = Pattern.compile("(?<![\\w/])/[\\w.~%+-]+(?:/[\\w.~%+-]*)*");
    private static final Pattern DOTTED = Pattern.compile("[\\w-]+(?:\\.[\\w-]+)+");
    private static final Pattern PHONE = Pattern.compile("\\+?\\d[\\d ()-]{6,}\\d");
    private static final Pattern TOKEN =
            Pattern.compile("(?=[\\w+/=-]*\\d)(?=[\\w+/=-]*[A-Za-z])[\\w+/=-]{20,}");
    private static final Pattern DIGITS = Pattern.compile("\\d{4,}");
    private static final Pattern MASKS = Pattern.compile("\u2026(?:[\\s.,;:]*\u2026)+");
    private static final Pattern SPACES = Pattern.compile("[\\s\\p{Cntrl}]+");
    private static final Pattern LETTER = Pattern.compile("\\p{L}");

    /**
     * An action's failure message, made safe to keep: the first line only, with anything that may
     * carry a parameter value (links, addresses, quoted text, paths, host or package names, phone
     * numbers, long numbers, tokens, {@code key=value}) replaced by an ellipsis, then capped. Null
     * when nothing readable is left.
     */
    static String sanitizeMessage(String raw) {
        if (raw == null) return null;
        String s = raw;
        int lineEnd = s.indexOf('\n');
        if (lineEnd >= 0) s = s.substring(0, lineEnd);
        lineEnd = s.indexOf('\r');
        if (lineEnd >= 0) s = s.substring(0, lineEnd);
        if (s.length() > 600) s = s.substring(0, 600);
        s = URL.matcher(s).replaceAll(MASK);
        s = EMAIL.matcher(s).replaceAll(MASK);
        s = QUOTED.matcher(s).replaceAll(MASK);
        s = KEY_VALUE.matcher(s).replaceAll("$1=" + MASK);
        s = PATH.matcher(s).replaceAll(MASK);
        s = DOTTED.matcher(s).replaceAll(MASK);
        s = PHONE.matcher(s).replaceAll(MASK);
        s = TOKEN.matcher(s).replaceAll(MASK);
        s = DIGITS.matcher(s).replaceAll(MASK);
        s = MASKS.matcher(s).replaceAll(MASK);
        s = SPACES.matcher(s).replaceAll(" ").trim();
        if (!LETTER.matcher(s.replace(MASK, "")).find()) return null;
        if (s.length() > MAX_MESSAGE_LENGTH) s = s.substring(0, MAX_MESSAGE_LENGTH - 1).trim() + MASK;
        return s;
    }

    /** One low-priority daemon thread, started by the first write. */
    private static final class DaemonScheduler implements Scheduler {
        private java.util.concurrent.ScheduledExecutorService executor;

        @Override
        public synchronized void schedule(Runnable task, long delayMs) {
            if (executor == null) {
                executor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                        com.overdrive.app.daemon.DaemonThreads.factory("AutomationRunHistory",
                                com.overdrive.app.daemon.DaemonThreads.Work.DATABASE));
            }
            executor.schedule(() -> {
                try {
                    task.run();
                } catch (Throwable t) {
                    logger.warn("Run history write failed: " + t.getClass().getSimpleName());
                }
            }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }
}
