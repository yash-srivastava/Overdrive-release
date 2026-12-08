package com.overdrive.app.telegram;

import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Telegram commands a feature adds to the owner's bot, as {@code /name …}. The bot only takes commands from the
 * owner's paired chat; one that none of its own handlers knows goes to the camera daemon over the surveillance IPC
 * with the bot's session token ({@code FEATURE_COMMAND}), which asks the handler registered here under that name. With
 * none registered the bot answers "unknown command", as before. Camera daemon.
 */
public final class TelegramCommands {
    private static final DaemonLogger logger = DaemonLogger.getInstance("TelegramCommands");
    /** A command's name: what follows the slash. */
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0,31}");
    /** The longest reply sent back (Telegram's own limit is 4096). */
    public static final int MAX_REPLY = 3_500;

    /** Answers one command. */
    public interface Handler {
        /**
         * The reply to {@code /name args…} (Telegram Markdown, as the bot's other replies). {@code args[0]} is the
         * command itself. An IPC thread: keep it bounded.
         */
        String handle(String[] args);
    }

    private static final Map<String, Handler> HANDLERS = new ConcurrentHashMap<>();

    private TelegramCommands() {}

    /** Answers {@code /name} with {@code handler}; false for a name that can't be a command. */
    public static boolean register(String name, Handler handler) {
        if (!valid(name) || handler == null) return false;
        HANDLERS.put(name, handler);
        return true;
    }

    public static void unregister(String name) {
        if (name != null) HANDLERS.remove(name);
    }

    /** Whether {@code name} (without the slash) can be a command. */
    public static boolean valid(@Nullable String name) {
        return name != null && NAME.matcher(name).matches();
    }

    /** The reply to {@code /name args…}, or null when nothing answers that name. Never throws. */
    @Nullable
    public static String run(String name, String[] args) {
        String key = name == null ? "" : name.toLowerCase(Locale.ROOT);
        Handler h = valid(key) ? HANDLERS.get(key) : null;
        if (h == null) return null;
        String reply;
        try {
            reply = h.handle(args == null || args.length == 0 ? new String[] {"/" + key} : args);
        } catch (Throwable t) {
            logger.warn("Telegram /" + key + " failed: " + t.getClass().getSimpleName());
            reply = null;
        }
        if (reply == null || reply.trim().isEmpty()) reply = TelegramMessages.get("router.feature_failed");
        return reply.length() > MAX_REPLY ? reply.substring(0, MAX_REPLY) : reply;
    }
}
