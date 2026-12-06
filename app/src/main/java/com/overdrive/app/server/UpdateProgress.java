package com.overdrive.app.server;

import org.json.JSONObject;

/** Shared interpretation of the install-progress file for HTTP and IPC polling. */
final class UpdateProgress {
    private static final long STALE_MS = 5 * 60 * 1000L;

    private UpdateProgress() {}

    static JSONObject parse(String json) {
        if (json == null || json.isEmpty()) return null;
        try {
            JSONObject parsed = new JSONObject(json);
            long ts = parsed.optLong("ts", 0);
            String phase = parsed.optString("phase", "");
            boolean terminal = "error".equals(phase) || "idle".equals(phase)
                    || ("installing".equals(phase) && parsed.optInt("percent", -1) == 100);
            // A daemon killed mid-update can leave a frozen non-terminal snapshot.
            if (!terminal && ts > 0 && System.currentTimeMillis() - ts > STALE_MS) return null;
            return parsed;
        } catch (Exception ignored) {
            // A poll may race the non-atomic writer and see incomplete JSON.
            return null;
        }
    }

    /** Progress line for an AppUpdater step in the app language; its English text only picks the phase. */
    static String stepMessage(String phase, String englishMessage) {
        switch (phase) {
            case "verifying": return Messages.get("messages.update_verifying");
            case "stopping_daemons": return Messages.get("messages.update_stopping_daemons");
            case "installing":
                return englishMessage != null && englishMessage.contains("installed")
                        ? Messages.get("messages.update_installing_finishing")
                        : Messages.get("messages.update_installing");
            default: return Messages.get("messages.update_downloading_indeterminate");
        }
    }

    static JSONObject idle() throws Exception {
        JSONObject result = new JSONObject();
        result.put("phase", "idle");
        result.put("percent", -1);
        result.put("message", "");
        return result;
    }
}
