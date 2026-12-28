package com.overdrive.app.byd;

import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.server.Messages;

import java.io.DataInputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.UUID;

/**
 * Daemon-side bridge that shows an on-screen toast/dialog for the "Show Toast" /
 * "Show Dialog" automation + key-mapping actions.
 *
 * <p>The daemon (UID 2000, {@code app_process}) has no UI surface, so — exactly like the
 * Play Audio / Speak path in {@link AudioPlaybackController} — this shells
 * {@code am start-foreground-service} against the exported app-process
 * {@code MessageOverlayService}, which draws a {@code TYPE_APPLICATION_OVERLAY} window in
 * the real app process.
 *
 * <p>Two dispatch flavours. {@link #showToast}/{@link #showDialog} are fire-and-forget (no
 * waitFor; the {@code am} launch is queued and nothing is learned about the outcome).
 * {@link #showToastAcknowledged}/{@link #showDialogAcknowledged} additionally wait — bounded by
 * {@link #ACK_TIMEOUT_MS} — for the service to report over a one-use loopback socket whether
 * the message actually reached the screen, and why not (or via which delivery fallback).
 * The automation / key-mapping API ({@code /api/vehicle/message})
 * and the remote-message API both use the acknowledged flavour: with fire-and-forget the
 * daemon logged "dispatched" for toasts the app process had silently refused (2026-09-23).
 */
public final class MessageOverlayController {

    private static final String TAG = "MessageOverlay";
    private static final DaemonLogger logger = DaemonLogger.getInstance(TAG);

    private static final String PKG = "com.overdrive.app";
    private static final String SERVICE = "com.overdrive.app/.overlay.MessageOverlayService";
    private static final String ACTION_DISMISS = "com.overdrive.app.action.DISMISS_MESSAGE";
    /**
     * Upper bound on waiting for the app process to acknowledge a message. A warm process
     * answers in well under a second; the budget exists for a COLD start (the a11y watchdog
     * force-stops and respawns the app process, after which the next {@code am} launch has to
     * bring the whole process up before the service can run). A genuine refusal (permission
     * gate) is acknowledged immediately and never waits this long; only "the service never
     * ran" burns the full timeout, and that IS the failure being reported.
     */
    private static final int ACK_TIMEOUT_MS = 5000;

    static {
        // A hidden Service Mode visit shows no message (each entry point refuses), and one already on screen goes.
        ServiceVisit.addListener(hidden -> {
            if (hidden) dismiss();
        });
    }

    private MessageOverlayController() {}

    public static final class DisplayResult {
        public final boolean displayed;
        /**
         * Why the message was NOT displayed — or, when {@link #displayed} is true and this is
         * non-empty, which fallback delivered it because the overlay window could not be
         * used. Empty for a clean overlay display.
         */
        public final String reason;

        private DisplayResult(boolean displayed, String reason) {
            this.displayed = displayed;
            this.reason = reason == null ? "" : reason;
        }

        public static DisplayResult displayed() {
            return new DisplayResult(true, "");
        }

        /** Displayed through a fallback transport; {@code reason} names that fallback. */
        public static DisplayResult degraded(String reason) {
            return new DisplayResult(true, reason);
        }

        public static DisplayResult failed(String reason) {
            return new DisplayResult(false, reason);
        }

        /** True when the message reached the screen only through a fallback path. */
        public boolean isDegraded() {
            return displayed && !reason.isEmpty();
        }
    }

    /**
     * Show a toast (auto-dismissing pill). {@code duration} = short|long,
     * {@code position} = top|center|bottom, {@code severity} = info|warning|alert.
     */
    public static boolean showToast(String message, String duration, String position, String severity) {
        if (message == null || message.trim().isEmpty()) {
            logger.warn("showToast: empty message");
            return false;
        }
        if (ServiceVisit.isHidden()) {
            logger.info("showToast: not shown, OverDrive is hidden by Service Mode");
            return false;
        }
        exec(toastCommand(message, duration, position, severity, ""));
        logger.info("showToast: dispatched to MessageOverlayService");
        return true;
    }

    /** Display the toast and wait briefly for WindowManager.addView(). */
    public static DisplayResult showToastAcknowledged(
            String message, String duration, String position, String severity) {
        if (message == null || message.trim().isEmpty()) {
            return DisplayResult.failed("Message is required");
        }
        return dispatchAcknowledged(ackArgs ->
                toastCommand(message, duration, position, severity, ackArgs));
    }

    /**
     * Show a dialog (title + body + OK button) as a non-focus-stealing overlay.
     * {@code button} defaults to OK; {@code timeoutSec} > 0 auto-dismisses even without OK.
     */
    public static boolean showDialog(String title, String message, String button,
                                     String severity, int timeoutSec) {
        if ((title == null || title.trim().isEmpty())
                && (message == null || message.trim().isEmpty())) {
            logger.warn("showDialog: empty title+message");
            return false;
        }
        if (ServiceVisit.isHidden()) {
            logger.info("showDialog: not shown, OverDrive is hidden by Service Mode");
            return false;
        }
        exec(dialogCommand(title, message, button, severity, timeoutSec, ""));
        logger.info("showDialog: dispatched to MessageOverlayService");
        return true;
    }

    /** Display the dialog and wait briefly for WindowManager.addView(). */
    public static DisplayResult showDialogAcknowledged(
            String title, String message, String button,
            String severity, int timeoutSec) {
        if ((title == null || title.trim().isEmpty())
                && (message == null || message.trim().isEmpty())) {
            return DisplayResult.failed("Message is required");
        }
        return dispatchAcknowledged(ackArgs ->
                dialogCommand(title, message, button, severity, timeoutSec, ackArgs));
    }

    /** Dismiss any showing toast/dialog. Idempotent (no-op if nothing is up). */
    public static void dismiss() {
        exec("am broadcast -a " + ACTION_DISMISS + " -p " + PKG);
        exec("am stopservice -n " + SERVICE);
    }

    private static String orDefault(String v, String def) {
        return (v == null || v.trim().isEmpty()) ? def : v.trim();
    }

    private interface CommandFactory {
        String create(String acknowledgementArgs);
    }

    private static DisplayResult dispatchAcknowledged(CommandFactory factory) {
        // Refused at once during a hidden Service Mode visit, so the caller doesn't wait out the acknowledgement.
        if (ServiceVisit.isHidden()) {
            return DisplayResult.failed(Messages.get("service_mode.paused_hidden"));
        }
        try (ServerSocket server = new ServerSocket()) {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(
                    InetAddress.getByName("127.0.0.1"), 0), 1);
            server.setSoTimeout(ACK_TIMEOUT_MS);
            String token = UUID.randomUUID().toString();
            String ackArgs = " --es ackPort " + q(String.valueOf(server.getLocalPort()))
                    + " --es ackToken " + q(token);
            exec(factory.create(ackArgs));

            try (Socket client = server.accept()) {
                client.setSoTimeout(1000);
                DataInputStream input = new DataInputStream(client.getInputStream());
                String receivedToken = input.readUTF();
                String status = input.readUTF();
                String reason = input.readUTF();
                if (!token.equals(receivedToken)) {
                    return DisplayResult.failed(
                            Messages.get("communicate.message_ack_rejected"));
                }
                boolean displayed = "DISPLAYED".equals(status);
                boolean reasonGiven = reason != null && !reason.trim().isEmpty();
                if (displayed) {
                    // A reason on a DISPLAYED ack means the service used the styled toast
                    // fallback (overlay window unavailable). Keep it so the caller can log
                    // the permission/window problem even though presentation was preserved.
                    return reasonGiven
                            ? DisplayResult.degraded(reason.trim())
                            : DisplayResult.displayed();
                }
                // The app process reports English detail: keep it in the log and return the
                // catalog text, which the Communicate page shows.
                if (reasonGiven) logger.warn("Message not displayed: " + reason.trim());
                return DisplayResult.failed(Messages.get("communicate.message_display_failed"));
            } catch (SocketTimeoutException timeout) {
                return DisplayResult.failed(
                        Messages.get("communicate.message_no_ack"));
            }
        } catch (Throwable error) {
            logger.warn("Message acknowledgement failed: " + error.getMessage());
            return DisplayResult.failed(Messages.get("communicate.message_service_unavailable"));
        }
    }

    private static String toastCommand(
            String message, String duration, String position, String severity,
            String ackArgs) {
        return "am start-foreground-service -n " + SERVICE
                + " --es kind toast"
                + " --es message " + q(message)
                + " --es duration " + q(orDefault(duration, "short"))
                + " --es position " + q(orDefault(position, "bottom"))
                + " --es severity " + q(orDefault(severity, "info"))
                + ackArgs;
    }

    private static String dialogCommand(
            String title, String message, String button,
            String severity, int timeoutSec, String ackArgs) {
        return "am start-foreground-service -n " + SERVICE
                + " --es kind dialog"
                + " --es title " + q(orDefault(title, ""))
                + " --es message " + q(orDefault(message, ""))
                + " --es button " + q(orDefault(button, "OK"))
                + " --es severity " + q(orDefault(severity, "info"))
                + " --ei timeoutSec " + Math.max(0, timeoutSec)
                + ackArgs;
    }

    /** Shell-quote one `am` extra value the POSIX way. */
    private static String q(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static void exec(String cmd) {
        try {
            Runtime.getRuntime().exec(new String[]{"sh", "-c", com.overdrive.app.util.ScratchRoot.remap(cmd)});
        } catch (Throwable t) {
            logger.warn("exec failed [" + cmd + "]: " + t.getMessage());
        }
    }
}
