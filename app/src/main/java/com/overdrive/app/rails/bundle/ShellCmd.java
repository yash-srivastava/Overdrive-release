package com.overdrive.app.rails.bundle;

import com.overdrive.app.util.ScratchRoot;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Runs one platform command (pm, cmd) as the daemon's own user, the shell, with a deadline. Arguments go straight to
 * exec, never through a shell, so nothing in them is interpreted. Bundle thread only.
 */
final class ShellCmd {
    private static final int MAX_OUTPUT = 8 * 1024;

    static final class Result {
        final int code;
        final String out;
        final boolean timedOut;

        Result(int code, String out, boolean timedOut) {
            this.code = code;
            this.out = out;
            this.timedOut = timedOut;
        }

        boolean ok() {
            return code == 0 && !timedOut;
        }

        /** The output on one line, trimmed, for the journal. */
        String brief() {
            String s = out.replace('\n', ' ').trim();
            if (s.length() > 300) s = s.substring(0, 300) + "…";
            return (timedOut ? "timed out" : "exit " + code) + (s.isEmpty() ? "" : ": " + s);
        }
    }

    private ShellCmd() {}

    static Result run(long timeoutMs, String... argv) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(argv).redirectErrorStream(true);
            ScratchRoot.applyEnv(pb);
            p = pb.start();
            p.getOutputStream().close();
            final Process proc = p;
            final StringBuilder out = new StringBuilder();
            Thread reader = new Thread(() -> drain(proc.getInputStream(), out), "BundleCmdOut");
            reader.setDaemon(true);
            reader.start();
            boolean done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!done) {
                p.destroyForcibly();
                reader.join(1000);
                return new Result(-1, snapshot(out), true);
            }
            reader.join(2000);
            return new Result(p.exitValue(), snapshot(out), false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (p != null) p.destroyForcibly();
            return new Result(-1, "interrupted", true);
        } catch (Throwable t) {
            if (p != null) p.destroyForcibly();
            return new Result(-1, t.getClass().getSimpleName() + ": " + t.getMessage(), false);
        }
    }

    private static void drain(InputStream in, StringBuilder out) {
        byte[] buf = new byte[2048];
        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                synchronized (out) {
                    if (out.length() < MAX_OUTPUT) out.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                }
            }
        } catch (Throwable ignored) {
            // The process ended or was killed.
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
                // Nothing left to read.
            }
        }
    }

    private static String snapshot(StringBuilder out) {
        synchronized (out) {
            return out.toString();
        }
    }
}
