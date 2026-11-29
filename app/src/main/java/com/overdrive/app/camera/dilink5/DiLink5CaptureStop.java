package com.overdrive.app.camera.dilink5;

import com.overdrive.app.util.ShellProcessScripts;

/** Shared DiLink 5 capture shutdown scripts for camera and update lifecycles. */
public final class DiLink5CaptureStop {

    private DiLink5CaptureStop() {}

    /**
     * SIGTERM every fast_cam_capture and wait up to 3 s: its handler stops and closes each camera
     * before the buffers are freed, which a SIGKILL mid-stream skips.
     */
    public static String gracefulStopScript() {
        return "FC_PIDS=$(ps -A -o PID,ARGS | grep -F 'fast_cam_capture' | grep -v grep "
                + "| awk -v self=$$ '$1 != self {print $1}')\n"
                + "if [ -n \"$FC_PIDS\" ]; then kill -TERM $FC_PIDS 2>/dev/null; FC_WAIT=0; "
                + "while [ $FC_WAIT -lt 30 ]; do FC_LIVE=; for FC_P in $FC_PIDS; do "
                + "[ -d /proc/$FC_P ] && FC_LIVE=1; done; [ -z \"$FC_LIVE\" ] && break; "
                + "sleep 0.1; FC_WAIT=$((FC_WAIT + 1)); done; fi\n";
    }

    /** Shared force-stop sequence used by OTA install and post-update reset. */
    public static String updateKillScriptIfSelected() {
        if (!isDiLink5Selected()) return "";
        return gracefulStopScript()
                + ShellProcessScripts.psAwkKillLine("fast_cam_capture")
                + ShellProcessScripts.psAwkKillLine("qcarcam_test")
                + "killall -9 fast_cam_capture 2>/dev/null\n"
                + "killall -9 qcarcam_test 2>/dev/null\n";
    }

    /** Confirms both current and legacy capture processes have exited after an OTA stop. */
    public static String updateVerificationScriptIfSelected() {
        if (!isDiLink5Selected()) return "";
        return "CAPTURE_PIDS=$(ps -A -o PID,ARGS | awk -v self=$$ "
                + "'$1 != self && ($0 ~ /fast_cam_capture/ || "
                + "$0 ~ /qcarcam_test/) {print $1}')\n"
                + "if [ -n \"$CAPTURE_PIDS\" ]; then "
                + "echo \"camera capture child still running: $CAPTURE_PIDS\" >&2; "
                + "exit 1; fi\n";
    }

    public static boolean isDiLink5Selected() {
        try {
            DiLink5Platform.refreshActiveMode();
            return DiLink5Platform.isSelected();
        } catch (Throwable ignored) {
            return false;
        }
    }
}
