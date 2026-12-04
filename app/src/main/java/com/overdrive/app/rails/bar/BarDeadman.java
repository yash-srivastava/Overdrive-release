package com.overdrive.app.rails.bar;

import android.graphics.Rect;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * The dead-man's switch for BYD's bar: a small shell, in its own session, that blocks reading a pipe from core. If core
 * dies by any means (a crash, SIGKILL, the out-of-memory killer) the kernel closes the pipe and the shell writes BYD's
 * original settings back. A clean stop restores in process first and then disarms it.
 *
 * <p>The originals travel as positional arguments, never as script text, so no value is ever parsed as a command. Costs
 * one sleeping process and no wake-ups. {@link #fire} restores on demand, for when core lives on but Android's system
 * server restarted under it.
 */
final class BarDeadman {
    /**
     * $1: policy_control to restore ("-" leave alone, "<null>" delete); $2: display 0 overscan l,t,r,b ("-"). Retries
     * once a second for up to two minutes while the system server can't take the writes (it is restarting).
     */
    private static final String SCRIPT = "read -r line\n"
            + "[ \"$line\" = disarm ] && exit 0\n"
            + "n=0\n"
            + "while :; do\n"
            + "  ok=1\n"
            + "  if [ \"$1\" != - ]; then\n"
            + "    if [ \"$1\" = '<null>' ]; then settings delete global policy_control >/dev/null 2>&1 || ok=0; "
            + "else settings put global policy_control \"$1\" >/dev/null 2>&1 || ok=0; fi\n"
            + "  fi\n"
            + "  if [ \"$2\" != - ]; then wm overscan \"$2\" >/dev/null 2>&1 || ok=0; fi\n"
            + "  [ $ok = 1 ] && exit 0\n"
            + "  n=$((n+1)); [ $n -ge 120 ] && exit 1\n"
            + "  sleep 1\n"
            + "done\n";

    private Process process;
    private OutputStream pipe;
    private String armedFor;

    /**
     * Arms the switch for the journal's originals, replacing an earlier one. Does nothing when nothing is changed.
     * Returns false when no switch could be started (core then still restores on a clean stop and at its next start).
     */
    synchronized boolean arm(BarJournal j) {
        String policy = j.policyTouched ? (j.policyOriginal == null ? "<null>" : j.policyOriginal) : "-";
        String overscan = j.overscanTouched ? flat(j.overscanOriginal) : "-";
        if ("-".equals(policy) && "-".equals(overscan)) {
            disarm();
            return true;
        }
        String key = policy + "|" + overscan;
        if (key.equals(armedFor) && process != null && process.isAlive()) return true;
        disarm();
        try {
            String setsid = new File("/system/bin/setsid").canExecute() ? "/system/bin/setsid" : null;
            ProcessBuilder pb = setsid != null
                    ? new ProcessBuilder(setsid, "/system/bin/sh", "-c", SCRIPT, "od-bar-deadman", policy, overscan)
                    : new ProcessBuilder("/system/bin/sh", "-c", SCRIPT, "od-bar-deadman", policy, overscan);
            pb.redirectErrorStream(true);
            pb.redirectOutput(new File("/dev/null"));
            process = pb.start();
            pipe = process.getOutputStream();
            armedFor = key;
            return true;
        } catch (Throwable t) {
            process = null;
            pipe = null;
            armedFor = null;
            return false;
        }
    }

    /** Tells the switch to exit without restoring. */
    synchronized void disarm() {
        Process p = process;
        OutputStream o = pipe;
        process = null;
        pipe = null;
        armedFor = null;
        if (o != null) {
            try {
                o.write("disarm\n".getBytes(StandardCharsets.US_ASCII));
                o.flush();
                o.close();
            } catch (Throwable ignored) {
                // It is gone already.
            }
        }
        if (p != null) {
            try {
                if (!p.waitFor(300, TimeUnit.MILLISECONDS)) p.destroy();
            } catch (Throwable ignored) {
                p.destroy();
            }
        }
    }

    /**
     * Restores now, from the switch's own process, and lets it go: for when core's binders died with Android's system
     * server (a soft reboot) and only a fresh process can reach the new one. False when no switch was armed.
     */
    synchronized boolean fire() {
        Process p = process;
        OutputStream o = pipe;
        process = null;
        pipe = null;
        armedFor = null;
        if (p == null || o == null || !p.isAlive()) return false;
        try {
            o.write("restore\n".getBytes(StandardCharsets.US_ASCII));
            o.flush();
        } catch (Throwable ignored) {
            // A closed pipe restores too.
        }
        try {
            o.close();
        } catch (Throwable ignored) {
            // Same.
        }
        return true;
    }

    synchronized boolean armed() {
        return process != null && process.isAlive();
    }

    @Nullable
    synchronized String describe() {
        return armedFor;
    }

    static String flat(Rect r) {
        return r.left + "," + r.top + "," + r.right + "," + r.bottom;
    }
}
