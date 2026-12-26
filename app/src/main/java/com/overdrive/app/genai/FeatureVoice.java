package com.overdrive.app.genai;

import com.overdrive.app.logging.DaemonLogger;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.regex.Pattern;

/**
 * Spoken commands features add to the hands-free assistant. Each is one more intent of {@link GenAiVoiceCommand}'s
 * tool, with what the driver named in {@code query}; with none the tool is as it was. Any thread.
 */
public final class FeatureVoice {
    private static final DaemonLogger logger = DaemonLogger.getInstance("VoiceIntent");

    /** Written as the catalogue's own intents ("area.command"); the tool-call log prints nothing else. */
    private static final Pattern INTENT = Pattern.compile("[a-z][a-z_.]{0,47}");

    /** How a command went. */
    public static final class Reply {
        public final boolean ok;
        /** What to tell the driver, in English: the assistant says it in the driver's language. */
        public final String say;

        public Reply(boolean ok, String say) {
            this.ok = ok;
            this.say = say;
        }
    }

    /** A command's side; never answers null. */
    public interface Handler {
        /** Does it, within a few seconds. {@code query} is "" when the driver named nothing. */
        Reply run(String query);
    }

    private static final class Command {
        final String description;
        final Handler handler;

        Command(String description, Handler handler) {
            this.description = description;
            this.handler = handler;
        }
    }

    private static final Map<String, Command> COMMANDS = new ConcurrentSkipListMap<>();

    private FeatureVoice() {}

    /**
     * Adds a command, in place of an earlier one of that name. Voice sessions that start from now on know it.
     *
     * @param intent      its name, such as {@code area.command}: lower case, and none the catalogue has
     * @param description one line for the model, in English: what it does and what goes in {@code query}
     * @return false (logged) when it is refused
     */
    public static boolean register(String intent, String description, Handler handler) {
        if (intent == null || !INTENT.matcher(intent).matches() || intent.startsWith("assistant.")
                || GenAiVoiceCommand.INTENTS.contains(intent)
                || description == null || description.trim().isEmpty() || handler == null) {
            logger.warn("Voice command '" + intent + "' of a feature refused");
            return false;
        }
        COMMANDS.put(intent, new Command(description.trim(), handler));
        return true;
    }

    public static void unregister(String intent) {
        if (intent != null) COMMANDS.remove(intent);
    }

    /** The handler of {@code intent}; null when no feature has it. */
    public static Handler handler(String intent) {
        Command command = intent == null ? null : COMMANDS.get(intent);
        return command == null ? null : command.handler;
    }

    static Set<String> intents() {
        return COMMANDS.keySet();
    }

    /** What the tool's description says about them; "" with none. */
    static String guide() {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, Command> e : COMMANDS.entrySet()) {
            out.append(out.length() == 0 ? " More commands, which use only the query field: " : " | ")
                    .append(e.getKey()).append(": ").append(e.getValue().description);
        }
        return out.toString();
    }
}
