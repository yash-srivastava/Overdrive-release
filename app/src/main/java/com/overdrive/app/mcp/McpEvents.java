package com.overdrive.app.mcp;

import com.overdrive.app.notifications.NotificationBus;
import com.overdrive.app.notifications.NotificationEvent;
import com.overdrive.app.server.Messages;

import org.json.JSONObject;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Owner notifications about agents, in category {@link #CATEGORY}: a control action an agent ran on the car, and
 * someone repeatedly trying invalid agent tokens (at most one alert every 10 minutes). Never throws, so a
 * notification problem can't affect a request.
 */
public final class McpEvents {

    /** Registered in {@code notifications-categories.json}. */
    public static final String CATEGORY = "remote_agent";
    static final long AUTH_ALERT_INTERVAL_MS = 10 * 60_000L;
    private static final int MAX_TITLE = 60;
    private static final int MAX_SUMMARY = 120;

    /** Hands an event to the bus; replaced in tests. */
    interface Publisher {
        void publish(NotificationEvent event);
    }

    static volatile Publisher publisher = event -> NotificationBus.get().publish(event);

    private static final AtomicLong SEQ = new AtomicLong(System.currentTimeMillis());
    private static final Object LOCK = new Object();
    // Guarded by LOCK (monotonic ms).
    private static boolean authAlertSent;
    private static long authAlertAtMs;

    private McpEvents() {}

    /** An agent's control action succeeded, e.g. "Muse (Phone)" / "Climate — on, 22 °C". */
    public static void controlDone(String tokenLabel, String toolTitle, String summary) {
        try {
            String what = McpAudit.clean(toolTitle, MAX_TITLE);
            if (what == null) what = Messages.get("notifications.agent_action_unnamed");
            String detail = McpAudit.clean(summary, MAX_SUMMARY);
            String body = detail == null ? what : Messages.get("notifications.agent_action_body", what, detail);
            String label = McpStore.cleanLabel(tokenLabel);
            JSONObject data = new JSONObject().put("label", label).put("tool", what)
                    .put("summary", detail == null ? "" : detail);
            publisher.publish(new NotificationEvent(CATEGORY, NotificationEvent.Severity.INFO, who(label), body,
                    "remote-agent-" + SEQ.incrementAndGet(), null, data));
        } catch (Throwable ignored) {
            // Never affects the request.
        }
    }

    /** Someone tried {@code count} invalid agent tokens; at most one alert every 10 minutes. */
    public static void authFailureBurst(int count) {
        if (count <= 0) return;
        try {
            if (!authAlertDue(System.nanoTime() / 1_000_000L)) return;
            JSONObject data = new JSONObject().put("attempts", count);
            publisher.publish(new NotificationEvent(CATEGORY, NotificationEvent.Severity.WARN,
                    Messages.get("notifications.agent_auth_failed_title"),
                    Messages.get("notifications.agent_auth_failed_body", count),
                    "remote-agent-auth", null, data));
        } catch (Throwable ignored) {
            // Never affects the request.
        }
    }

    /** True (and recorded) when no invalid-token alert went out in the last 10 minutes. */
    static boolean authAlertDue(long nowMs) {
        synchronized (LOCK) {
            if (authAlertSent && nowMs >= authAlertAtMs && nowMs - authAlertAtMs < AUTH_ALERT_INTERVAL_MS) {
                return false;
            }
            authAlertSent = true;
            authAlertAtMs = nowMs;
            return true;
        }
    }

    /** "Muse (label)", or "Muse" when the label is empty or already says so. */
    static String who(String label) {
        if (label == null || label.isEmpty() || label.toLowerCase(Locale.ROOT).equals("muse")) {
            return Messages.get("notifications.agent_action_title_unnamed");
        }
        return Messages.get("notifications.agent_action_title", label);
    }

    static void resetForTest() {
        synchronized (LOCK) {
            authAlertSent = false;
            authAlertAtMs = 0L;
        }
    }
}
