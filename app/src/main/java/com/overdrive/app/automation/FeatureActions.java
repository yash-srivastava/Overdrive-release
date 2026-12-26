package com.overdrive.app.automation;

import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.regex.Pattern;

/**
 * What features offer to automations, behind the one {@code feature} action. A saved automation holds
 * {@code owner:id}, which stays valid while that feature isn't registered. Any thread.
 */
public final class FeatureActions {
    private static final DaemonLogger logger = DaemonLogger.getInstance("Automations");

    /** One option's id within its owner. */
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    /** A feature's side. The editor's catalogue reads the title and the options each time it is asked for. */
    public interface Provider {
        /** The feature's name, in the language {@code Messages.get} answers in now. */
        String title();

        /** What it can do now, {@code {id, label}} each; an id is 1 to 64 letters, digits or {@code . _ : -}. */
        JSONArray options();

        /**
         * Does {@code id} on the automations' own thread, so keep it short; false when it didn't happen. A saved
         * automation may still name an option that is gone.
         */
        boolean run(String id);
    }

    private static final Map<String, Provider> PROVIDERS = new ConcurrentSkipListMap<>();

    private FeatureActions() {}

    /**
     * Offers {@code provider}'s options, in place of any {@code owner} offered before.
     *
     * @param owner the feature's short id, as in {@link FeatureAutomations}
     * @return false (logged) for an invalid owner or no provider
     */
    public static boolean register(String owner, Provider provider) {
        if (!FeatureAutomations.validOwner(owner) || provider == null) {
            logger.warn("Feature actions of '" + owner + "' refused");
            return false;
        }
        PROVIDERS.put(owner, provider);
        return true;
    }

    /** Offers nothing of {@code owner}'s any more; automations that use it stay saved. */
    public static void unregister(String owner) {
        if (owner != null) PROVIDERS.remove(owner);
    }

    /** Whether a saved automation may hold {@code value}: only its form, as its feature may register later. */
    public static boolean isValid(String value) {
        int colon = value == null ? -1 : value.indexOf(':');
        return colon > 0 && FeatureAutomations.validOwner(value.substring(0, colon))
                && ID.matcher(value.substring(colon + 1)).matches();
    }

    /** Every feature's options for the editor, {@code {id: "owner:id", label: "Title: label"}}; empty with none. */
    public static JSONArray options() {
        JSONArray all = new JSONArray();
        for (Map.Entry<String, Provider> feature : PROVIDERS.entrySet()) {
            try {
                String title = feature.getValue().title();
                JSONArray own = feature.getValue().options();
                for (int i = 0; own != null && i < own.length(); i++) {
                    JSONObject option = own.optJSONObject(i);
                    String id = feature.getKey() + ":" + (option == null ? "" : option.optString("id"));
                    // The parser would refuse the whole automation for it.
                    if (!isValid(id)) {
                        logger.warn("Feature action '" + id + "' not listed: invalid id");
                        continue;
                    }
                    all.put(new JSONObject().put("id", id)
                            .put("label", title + ": " + option.optString("label", id)));
                }
            } catch (Throwable t) {
                logger.warn("Feature actions of " + feature.getKey() + " not listed: " + t);
            }
        }
        return all;
    }

    /** Runs {@code value}; false (logged) when its feature isn't registered, refuses or fails. */
    public static boolean run(String value) {
        int colon = value == null ? -1 : value.indexOf(':');
        Provider provider = colon < 0 ? null : PROVIDERS.get(value.substring(0, colon));
        if (provider == null) {
            logger.warn("Feature action " + value + " not run: its feature isn't registered");
            Automations.noteActionFailure("not_executed", null);
            return false;
        }
        try {
            if (provider.run(value.substring(colon + 1))) {
                logger.info("Feature action " + value + " done");
                return true;
            }
            logger.warn("Feature action " + value + " not done: its feature refused it");
        } catch (Throwable t) {
            logger.warn("Feature action " + value + " failed: " + t);
        }
        return false;
    }
}
