package com.overdrive.app.daemon.telegram;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A command none of the bot's own handlers knows may be one a feature added in the camera daemon
 * ({@link com.overdrive.app.telegram.TelegramCommands}): asked there over the surveillance IPC, which needs the bot's
 * session token (the bot adds it to every request on that port). Only the owner's paired chat reaches the router.
 */
final class FeatureCommandRelay {
    private static final int CAMERA_IPC_PORT = 19877;
    private static final int TIMEOUT_MS = 8_000;
    private static final int MAX_ARGS = 16;

    private FeatureCommandRelay() {}

    /**
     * Asks the camera daemon to answer {@code args} ({@code args[0]} is the command, with its slash). True when a
     * feature answered (the reply is sent); false when none did; null when the camera daemon couldn't be asked.
     */
    static Boolean relay(long chatId, String[] args, CommandContext ctx) {
        String name = args[0].length() > 1 ? args[0].substring(1).toLowerCase(java.util.Locale.ROOT) : "";
        if (!com.overdrive.app.telegram.TelegramCommands.valid(name)) return false;
        JSONObject req = new JSONObject();
        try {
            req.put("command", "FEATURE_COMMAND");
            req.put("name", name);
            JSONArray a = new JSONArray();
            for (int i = 0; i < args.length && i < MAX_ARGS; i++) a.put(args[i]);
            req.put("args", a);
        } catch (Exception e) {
            return false;
        }
        JSONObject resp = ctx.sendIpcCommand(CAMERA_IPC_PORT, req, TIMEOUT_MS);
        if (resp == null || !resp.optBoolean("success", false)) return null;
        if (!resp.optBoolean("handled", false)) return false;
        ctx.sendMessage(chatId, resp.optString("text", ""));
        return true;
    }
}
