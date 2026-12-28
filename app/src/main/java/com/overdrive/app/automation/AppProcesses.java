package com.overdrive.app.automation;

import com.overdrive.app.logging.DaemonLogger;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntUnaryOperator;

/**
 * Whether an app has a live process, in the foreground or the background, for the "App running"
 * condition ({@link com.overdrive.app.automation.condition.AppRunningCondition}). Read from /proc
 * when the condition is evaluated: no shell, no binder call, no poller. Android names an app's main
 * process after its package and its other processes "package:name"; that name is argv[0] of
 * /proc/PID/cmdline.
 *
 * <p>One pass reads every process and answers for every package for {@link #CACHE_MS}. The answer is
 * unknown (null) when /proc cannot be listed, the pass takes over {@link #SCAN_BUDGET_MS}, or it reads
 * no other user's process: with /proc mounted hidepid, "not found" would only mean "not ours".
 */
public final class AppProcesses {
    /** How long one pass over /proc answers. */
    static final long CACHE_MS = 1_000L;
    /** Longer, and a pass gives up (unknown) instead of holding up the automation runner. Generous for ACC-on load. */
    static final long SCAN_BUDGET_MS = 1_000L;
    /** Enough of argv[0] to compare a package of up to 255 characters and the ':' after it. */
    private static final int NAME_BYTES = 256;

    private static final Object LOCK = new Object();
    private static List<Proc> table;        // LOCK; null when the last pass could not read /proc
    private static long tableAtNanos;       // LOCK
    private static boolean haveTable;       // LOCK
    private static final AtomicBoolean warned = new AtomicBoolean();

    private AppProcesses() {}

    /** One /proc entry: argv[0] ("" for a kernel thread, null when unreadable) and its owner (-1: not looked up). */
    static final class Proc {
        final String name;
        final int uid;

        Proc(String name, int uid) {
            this.name = name;
            this.uid = uid;
        }
    }

    /** TRUE when {@code pkg} has a live process, FALSE when it has none, null when that cannot be told. */
    public static Boolean isRunning(String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        int ownUid = android.os.Process.myUid();
        List<Proc> procs = table(ownUid);
        Boolean running = isRunning(procs, pkg, ownUid);
        if (running == null && warned.compareAndSet(false, true)) {
            DaemonLogger.getInstance("Automations").warn("App running has no value: "
                    + (procs == null ? "/proc unreadable or slower than " + SCAN_BUDGET_MS + " ms"
                    : "/proc shows no other user's process (hidepid)"));
        }
        return running;
    }

    /**
     * TRUE when {@code procs} holds a process of {@code pkg}; FALSE when it holds none and another
     * user's process was read; null when there is no table or only our own processes were read.
     */
    static Boolean isRunning(List<Proc> procs, String pkg, int ownUid) {
        if (procs == null || pkg == null || pkg.isEmpty()) return null;
        boolean otherUser = false;
        for (Proc p : procs) {
            if (p.name == null) continue; // exited since the listing, or hidden from us
            if (isProcessOf(p.name, pkg)) return Boolean.TRUE;
            if (p.uid >= 0 && p.uid != ownUid) otherUser = true;
        }
        return otherUser ? Boolean.FALSE : null;
    }

    /** Process {@code name} is {@code pkg}'s main process or one of its "pkg:name" ones; com.foo is not com.foobar. */
    static boolean isProcessOf(String name, String pkg) {
        if (pkg.isEmpty() || !name.startsWith(pkg)) return false;
        return name.length() == pkg.length() || name.charAt(pkg.length()) == ':';
    }

    private static List<Proc> table(int ownUid) {
        synchronized (LOCK) {
            if (haveTable && System.nanoTime() - tableAtNanos < TimeUnit.MILLISECONDS.toNanos(CACHE_MS)) {
                return table;
            }
            table = read(new File("/proc"), ownUid, android.os.Process.myPid(), AppProcesses::ownerOf,
                    TimeUnit.MILLISECONDS.toNanos(SCAN_BUDGET_MS));
            tableAtNanos = System.nanoTime();
            haveTable = true;
            return table;
        }
    }

    /**
     * One pass over {@code proc}: an entry per numbered directory, with the owner of readable entries
     * looked up until one belongs to another user than {@code ownUid}. Never for {@code ownPid}: a
     * non-dumpable process shows as root's, and hidepid always lets a process see itself. Null when
     * {@code proc} cannot be listed or the pass takes longer than {@code budgetNanos}.
     */
    static List<Proc> read(File proc, int ownUid, int ownPid, IntUnaryOperator ownerOf, long budgetNanos) {
        long start = System.nanoTime();
        String[] entries = proc.list();
        if (entries == null) return null;
        List<Proc> out = new ArrayList<>(entries.length);
        byte[] buf = new byte[NAME_BYTES];
        boolean otherUser = false;
        for (String entry : entries) {
            int pid = pid(entry);
            if (pid <= 0) continue;
            if (System.nanoTime() - start > budgetNanos) return null;
            String name = argv0(new File(new File(proc, entry), "cmdline"), buf);
            int uid = -1;
            if (name != null && !otherUser && pid != ownPid) {
                uid = ownerOf.applyAsInt(pid);
                otherUser = uid >= 0 && uid != ownUid;
            }
            out.add(new Proc(name, uid));
        }
        return out;
    }

    /** The pid a /proc entry names, or -1 for the other entries (self, net, ...). */
    static int pid(String entry) {
        if (entry.isEmpty() || entry.length() > 9) return -1;
        for (int i = 0; i < entry.length(); i++) {
            char c = entry.charAt(i);
            if (c < '0' || c > '9') return -1;
        }
        return Integer.parseInt(entry);
    }

    /** argv[0] of a cmdline file: up to the first NUL, "" when empty (a kernel thread), null when unreadable. */
    static String argv0(File cmdline, byte[] buf) {
        try (FileInputStream in = new FileInputStream(cmdline)) {
            int n = 0;
            int r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            int end = 0;
            while (end < n && buf[end] != 0) end++;
            return new String(buf, 0, end, StandardCharsets.ISO_8859_1);
        } catch (Exception e) {
            return null;
        }
    }

    /** The owner of /proc/PID (the process's user), or -1 when it cannot be read. */
    private static int ownerOf(int pid) {
        try {
            return android.system.Os.stat("/proc/" + pid).st_uid;
        } catch (Exception e) {
            return -1;
        }
    }
}
