package com.overdrive.app.notifications;

import com.overdrive.app.surveillance.Actor;
import com.overdrive.app.surveillance.SurveillanceConfig;

/**
 * NotificationGate — Decides whether a recording's peak severity warrants a
 * push notification, given user-configured tier toggles.
 *
 * Single decision function so the rule lives in one place. Defaults match the
 * SurveillanceConfig defaults: NOTICE off, ALERT on, CRITICAL on.
 */
public final class NotificationGate {

    private NotificationGate() {}

    public static boolean shouldPush(Actor.Severity sev, SurveillanceConfig cfg) {
        if (cfg == null) {
            // Null config means "config not yet loaded" — never silently
            // drop a notification on the user, especially since the
            // start-stage banner already published unconditionally on
            // a null config. Suppressing the final stage would leave the
            // user with a stale "Recording in progress…" banner that
            // never gets replaced.
            return true;
        }
        if (sev == null) return true;  // unknown severity → don't drop
        switch (sev) {
            case CRITICAL: return cfg.isPushCritical();
            case ALERT:    return cfg.isPushAlerts();
            case NOTICE:   return cfg.isPushNotices();
            default:       return false;
        }
    }

    /**
     * Convenience: derive recording-level severity from a list of actors and
     * decide whether to push.
     */
    public static boolean shouldPush(java.util.List<Actor> actors, SurveillanceConfig cfg) {
        return shouldPush(maxSeverity(actors), cfg);
    }

    /**
     * Telegram-tier gate. Reads the per-severity tier toggles
     * (tierNotices/tierAlerts/tierCritical) from
     * {@link com.overdrive.app.telegram.config.UnifiedTelegramConfig} so
     * the daemon process and the app process see the same value the
     * moment the user flips the toggle — no daemon restart needed.
     *
     * The {@code SurveillanceConfig} parameter is ignored and kept only
     * so existing call sites don't have to change argument shape.
     * forceReload() bypasses the per-process mtime cache so a write from
     * the OTHER UID is picked up immediately.
     *
     * Unknown-severity-allows-through is preserved — never silently drop
     * a notification of an unrecognised severity.
     */
    public static boolean shouldTelegram(Actor.Severity sev, SurveillanceConfig cfg) {
        if (sev == null) return true;
        try {
            com.overdrive.app.config.UnifiedConfigManager.forceReload();
            switch (sev) {
                case CRITICAL: return com.overdrive.app.telegram.config.UnifiedTelegramConfig.isTierCritical();
                case ALERT:    return com.overdrive.app.telegram.config.UnifiedTelegramConfig.isTierAlerts();
                case NOTICE:   return com.overdrive.app.telegram.config.UnifiedTelegramConfig.isTierNotices();
                default:       return false;
            }
        } catch (Exception e) {
            // Read failure shouldn't suppress an alert — the user-visible
            // failure mode for "nothing arrives" is much worse than
            // "something arrives that the user didn't want".
            return true;
        }
    }

    public static boolean shouldTelegram(java.util.List<Actor> actors, SurveillanceConfig cfg) {
        return shouldTelegram(maxSeverity(actors), cfg);
    }

    /**
     * Severity floor for an event the engine recorded on motion evidence alone.
     * Raises NOTICE to ALERT when the motion at the trigger camera is genuinely
     * unresolved, a person is confirmed there, or the trigger was a trusted HIGH
     * loiter at MID/NEAR range. A classified vehicle or animal at NOTICE keeps its
     * own severity: the trigger's distance estimate (bbox height, fisheye-warped)
     * must not promote a passing car to ALERT. Never lowers a severity.
     * <p>
     * Actors seen only on other cameras do not count: they say nothing about the
     * motion at the car that triggered the event.
     * <pre>
     * actor severity | trigger                      | triggerCamActors | person | result
     * ---------------+------------------------------+------------------+--------+-------
     * ALERT/CRITICAL | any                          | any              | any    | unchanged
     * NOTICE         | trusted HIGH close           | any              | any    | ALERT
     * NOTICE         | strong (NEAR / MID+approach) | 0                | -      | ALERT
     * NOTICE         | strong (NEAR / MID+approach) | &gt;=1             | yes    | ALERT
     * NOTICE         | strong (NEAR / MID+approach) | &gt;=1             | no     | NOTICE
     * NOTICE         | not strong                   | any              | any    | NOTICE
     * </pre>
     *
     * @param actorSeverity           severity derived from the actors ({@link #maxSeverity})
     * @param triggerCamActors        classified, non-static actors whose cameraMask includes the trigger camera
     * @param triggerCamPerson        one of those actors is a confirmed person
     * @param strongThreatTrigger     trigger was trusted-HIGH close, NEAR or MID+approaching
     * @param trustedHighClose        trigger was a trusted-HIGH loiter at MID/NEAR (subset of the above)
     */
    public static Actor.Severity applyMotionEvidenceFloor(Actor.Severity actorSeverity,
                                                          int triggerCamActors,
                                                          boolean triggerCamPerson,
                                                          boolean strongThreatTrigger,
                                                          boolean trustedHighClose) {
        if (actorSeverity != Actor.Severity.NOTICE) return actorSeverity;
        if (trustedHighClose
                || (strongThreatTrigger && (triggerCamActors == 0 || triggerCamPerson))) {
            return Actor.Severity.ALERT;
        }
        return actorSeverity;
    }

    /**
     * True when an actor (its {@code cameraMask}) was seen on a camera in the trigger-quadrant mask.
     * An empty mask (no trigger camera known) matches nothing, so the floor treats the motion as unresolved.
     */
    public static boolean seenOnTriggerCamera(int actorCameraMask, int triggerQuadMask) {
        return (actorCameraMask & triggerQuadMask) != 0;
    }

    public static Actor.Severity maxSeverity(java.util.List<Actor> actors) {
        if (actors == null || actors.isEmpty()) return Actor.Severity.NOTICE;
        Actor.Severity max = Actor.Severity.NOTICE;
        for (Actor a : actors) {
            if (a.peakSeverity != null && a.peakSeverity.ordinal() > max.ordinal()) {
                max = a.peakSeverity;
            }
        }
        return max;
    }
}
