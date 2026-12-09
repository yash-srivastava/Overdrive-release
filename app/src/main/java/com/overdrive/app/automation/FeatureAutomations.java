package com.overdrive.app.automation;

import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Automations a feature owns: the feature creates and removes them, not the owner. They run in the same engine as the
 * owner's (the same triggers, conditions, pollers and actions, so a signal they use is polled only while they exist),
 * but:
 * <ul>
 *   <li>they are hidden from the owner: the automation list, export and backups, the pickers, the shortcut keys, the
 *   assistant's view, and every id-based edit, run or delete refuse them;</li>
 *   <li>the owner's bulk operations (an import that replaces everything, a reload of the owner's file) leave them
 *   alone, so nothing the owner does pauses them by mistake;</li>
 *   <li>they survive a daemon restart (one file per owner beside the owner's, {@code feature-<owner>.json}) until the
 *   feature {@link #clear}s them;</li>
 *   <li>they may use the {@code featureEvent} action, hidden from the owner's catalog, which tells the owning feature's
 *   {@link Callback} that one of them fired.</li>
 * </ul>
 * With no feature registering any, nothing here runs and the engine behaves exactly as before.
 */
public final class FeatureAutomations {
    private static final DaemonLogger logger = DaemonLogger.getInstance("Automations");

    /** Every feature-owned automation's engine id starts with this: {@code feature:<owner>:<key>}. */
    public static final String ID_PREFIX = "feature:";

    /** An owner's name: a feature's short id. */
    private static final Pattern OWNER = Pattern.compile("[a-z][a-z0-9_-]{0,23}");
    /** One automation's key within its owner. */
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_-]{1,40}");
    /** The most automations one owner may have. */
    static final int MAX_PER_OWNER = 64;
    private static final String FILE_PREFIX = "feature-";
    private static final String FILE_SUFFIX = ".json";

    /** Hears its own automations' {@code featureEvent} actions. */
    public interface Callback {
        /**
         * One of the owner's automations ran its {@code featureEvent} action.
         *
         * @param key the automation's key within the owner
         * @param event the action's event name
         */
        void onEvent(String key, String event);
    }

    private static final Map<String, Callback> CALLBACKS = new ConcurrentHashMap<>();
    private static final Object LOCK = new Object();
    @Nullable private static volatile File dirForTest;

    private FeatureAutomations() {}

    /**
     * Replaces every automation {@code owner} has with those in {@code automationsJson}: an object of key to
     * automation, in the owner's automation format ({@code {"speed":{"triggers":[…],"conditions":[…],"actions":[…]}}}).
     * All or nothing: one invalid entry, an invalid key, or more than {@link #MAX_PER_OWNER} refuses the whole set and
     * changes nothing. Saved for the next daemon start. Any thread.
     *
     * @return true when the set is in force
     */
    public static boolean put(String owner, String automationsJson) {
        if (!validOwner(owner) || automationsJson == null) return false;
        JSONObject json;
        try {
            json = new JSONObject(automationsJson);
        } catch (Exception e) {
            logger.warn("Feature automations for " + owner + " refused: not a JSON object");
            return false;
        }
        Map<String, Automation> parsed = parse(owner, json);
        if (parsed == null) return false;
        synchronized (LOCK) {
            Automations.replaceFeatureAutomations(owner, parsed);
            if (!save(owner, json)) {
                logger.warn("Feature automations for " + owner + " are in force but NOT saved; a restart drops them");
            }
        }
        logger.info("Feature automations for " + owner + ": " + parsed.size() + " in force");
        return true;
    }

    /** Removes every automation {@code owner} has, from the engine and from disk. Any thread. */
    public static void clear(String owner) {
        if (!validOwner(owner)) return;
        synchronized (LOCK) {
            Automations.replaceFeatureAutomations(owner, Collections.emptyMap());
            File dir = dir();
            for (String suffix : new String[] {"", ".bak", ".tmp"}) {
                //noinspection ResultOfMethodCallIgnored
                new File(dir, FILE_PREFIX + owner + FILE_SUFFIX + suffix).delete();
            }
        }
        logger.info("Feature automations for " + owner + " cleared");
    }

    /** The keys {@code owner}'s automations have now, sorted (for the debug log and tests). */
    public static List<String> keys(String owner) {
        List<String> out = new ArrayList<>();
        if (!validOwner(owner)) return out;
        String prefix = ID_PREFIX + owner + ":";
        for (String id : Automations.featureIds()) {
            if (id.startsWith(prefix)) out.add(id.substring(prefix.length()));
        }
        Collections.sort(out);
        return out;
    }

    /** The callback for {@code owner}'s {@code featureEvent} actions; null removes it. */
    public static void setCallback(String owner, @Nullable Callback callback) {
        if (!validOwner(owner)) return;
        if (callback == null) CALLBACKS.remove(owner); else CALLBACKS.put(owner, callback);
    }

    // ── The engine's side ────────────────────────────────────────────────────────────────────────────────────

    /** Whether {@code id} names a feature-owned automation. */
    static boolean isFeatureId(@Nullable String id) {
        return id != null && id.startsWith(ID_PREFIX);
    }

    /**
     * The {@code featureEvent} action ran in automation {@code id} (the running one): told to its owner's callback.
     * Refused (logged) for an automation that isn't feature-owned, so an owner's automation never speaks for a feature.
     */
    public static void fire(@Nullable String id, String event) {
        if (!isFeatureId(id)) {
            logger.warn("featureEvent refused: it only runs in a feature's own automation");
            return;
        }
        String rest = id.substring(ID_PREFIX.length());
        int colon = rest.indexOf(':');
        if (colon <= 0) return;
        String owner = rest.substring(0, colon);
        String key = rest.substring(colon + 1);
        Callback cb = CALLBACKS.get(owner);
        if (cb == null) {
            logger.info("featureEvent " + event + " from " + id + ": " + owner + " is not listening");
            return;
        }
        try {
            cb.onEvent(key, event == null ? "" : event);
        } catch (Throwable t) {
            logger.warn("featureEvent " + event + " for " + owner + " failed: " + t);
        }
    }

    /** Daemon start: every owner's saved automations back in force. Called by the engine's own startup. */
    static void loadAll() {
        File[] files = dir().listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName();
            if (!name.startsWith(FILE_PREFIX) || !name.endsWith(FILE_SUFFIX)) continue;
            String owner = name.substring(FILE_PREFIX.length(), name.length() - FILE_SUFFIX.length());
            if (!validOwner(owner)) continue;
            JSONObject json = read(f);
            if (json == null) json = read(new File(f.getPath() + ".bak"));
            Map<String, Automation> parsed = json == null ? null : parse(owner, json);
            if (parsed == null) {
                logger.warn("Feature automations for " + owner + " not loaded: unreadable or invalid");
                continue;
            }
            Automations.installFeatureAutomationsAtStart(owner, parsed);
            logger.info("Feature automations for " + owner + ": " + parsed.size() + " loaded");
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────────────────────────────────

    static boolean validOwner(@Nullable String owner) {
        return owner != null && OWNER.matcher(owner).matches();
    }

    /** Engine id to automation for every entry, or null when any is invalid. */
    @Nullable
    private static Map<String, Automation> parse(String owner, JSONObject json) {
        if (json.length() > MAX_PER_OWNER) {
            logger.warn("Feature automations for " + owner + " refused: " + json.length() + " > " + MAX_PER_OWNER);
            return null;
        }
        Map<String, Automation> out = new LinkedHashMap<>();
        Iterator<String> keys = json.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            JSONObject a = json.optJSONObject(key);
            Automation parsed = KEY.matcher(key).matches() && a != null ? Automation.fromJson(a) : null;
            if (parsed == null || Automations.hasInvalidMqttChannel(parsed)) {
                logger.warn("Feature automations for " + owner + " refused: invalid entry '" + key + "'");
                return null;
            }
            out.put(ID_PREFIX + owner + ":" + key, parsed);
        }
        return out;
    }

    private static boolean save(String owner, JSONObject json) {
        File dir = dir();
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) return false;
        File live = new File(dir, FILE_PREFIX + owner + FILE_SUFFIX);
        File tmp = new File(dir, live.getName() + ".tmp");
        File bak = new File(dir, live.getName() + ".bak");
        byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
        return AutomationStoreFiles.save(tmp, live, bak, bytes,
                file -> AutomationStoreFiles.isParseable(file, "feature automation", logger::warn),
                "feature automations", logger::error);
    }

    @Nullable
    private static JSONObject read(File f) {
        if (!f.isFile()) return null;
        try {
            return AutomationStoreFiles.readObject(f);
        } catch (Exception unreadable) {
            return null;
        }
    }

    private static File dir() {
        File test = dirForTest;
        return test != null ? test : Automations.home();
    }

    /** Tests: where the files go (null: beside the owner's automations). */
    static void setDirForTest(@Nullable File dir) {
        dirForTest = dir;
    }
}
