package com.overdrive.app.policy;

import androidx.annotation.Nullable;

import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.logging.DaemonLogger;

/**
 * A veto the car's own control surfaces ask before they act: the voice assistant ({@link #VOICE}, the action is the
 * intent or the hands-free action type), key mapping ({@link #KEYMAP}, the bound action's kind) and the launcher's
 * vehicle commands over the rails ({@link #RAILS}, the command's type name). A feature registers one with
 * {@link #set}; with none, every action is allowed, as before.
 *
 * <p>During a hidden Service Mode visit nothing is allowed: OverDrive does nothing to the car by itself then. That is
 * checked here, not through {@link #set}, so a feature's veto keeps the one slot.
 *
 * <p>Only surfaces in the car ask. The owner's authenticated remote API never does, so a veto can't lock the owner out
 * from the phone. A veto that throws allows the action (and is logged once): a fault there must never stop a safety
 * control such as defrost.
 */
public final class OnCarPolicy {
    /** The voice assistant: local intents and hands-free actions. */
    public static final String VOICE = "voice";
    /** A physical key's mapped action. */
    public static final String KEYMAP = "keymap";
    /** The launcher's vehicle commands over the rails. */
    public static final String RAILS = "rails";
    /**
     * The OverDrive Launcher Home's Car control tiles: the action is the control's id (glasskit CarControls), whose
     * Launcher Modes lock its catalog entry names (CarControls.Control.lock).
     */
    public static final String HOME = "home";

    /** Decides whether a surface may act. Any thread; keep it quick (it runs on input and command paths). */
    public interface Veto {
        /** True to let {@code surface} do {@code action}. */
        boolean allows(String surface, String action);
    }

    private static final DaemonLogger log = DaemonLogger.getInstance("OnCarPolicy");
    @Nullable private static volatile Veto veto;
    private static volatile boolean faultLogged;

    private OnCarPolicy() {}

    /** Puts {@code v} in force; null allows everything again. */
    public static void set(@Nullable Veto v) {
        veto = v;
        faultLogged = false;
    }

    /**
     * Whether {@code surface} may do {@code action} now: false during a hidden Service Mode visit, else the veto's
     * answer, or true with none. Never throws.
     */
    public static boolean allows(String surface, String action) {
        // Every surface that asks runs in the camera daemon, which holds the visit's state.
        if (ServiceVisit.isHidden()) return false;
        Veto v = veto;
        if (v == null) return true;
        try {
            return v.allows(surface, action == null ? "" : action);
        } catch (Throwable t) {
            if (!faultLogged) {
                faultLogged = true;
                try {
                    log.warn("On-car veto failed (" + t.getClass().getSimpleName() + "); allowing " + surface + " "
                            + action);
                } catch (Throwable ignored) {
                    // Logging is diagnostic only.
                }
            }
            return true;
        }
    }
}
