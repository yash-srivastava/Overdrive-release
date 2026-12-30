package com.overdrive.app.automation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.AppProcesses.Proc;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class AppProcessesTest {
    private static final int SHELL = 2000;
    private static final int ROOT = 0;
    private static final int APP = 10050;
    private static final int OWN_PID = 4000;
    private static final String PKG = "com.example.music";

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void mainProcessIsRunning() {
        assertEquals(Boolean.TRUE, AppProcesses.isRunning(
                procs(new Proc("/system/bin/init", ROOT), new Proc(PKG, APP)), PKG, SHELL));
    }

    @Test public void secondaryProcessIsRunning() {
        assertEquals(Boolean.TRUE, AppProcesses.isRunning(
                procs(new Proc("/system/bin/init", ROOT), new Proc(PKG + ":playback", APP)), PKG, SHELL));
    }

    @Test public void aLongerPackageIsNotThisApp() {
        assertFalse(AppProcesses.isProcessOf("com.foobar", "com.foo"));
        assertFalse(AppProcesses.isProcessOf("com.foo.bar", "com.foo"));
        assertFalse(AppProcesses.isProcessOf("com.foo_zygote", "com.foo"));
        assertFalse(AppProcesses.isProcessOf("com.fo", "com.foo"));
        assertTrue(AppProcesses.isProcessOf("com.foo", "com.foo"));
        assertTrue(AppProcesses.isProcessOf("com.foo:remote", "com.foo"));
        assertEquals(Boolean.FALSE, AppProcesses.isRunning(procs(new Proc("/system/bin/init", ROOT),
                new Proc("com.foobar", APP), new Proc("com.foo.bar:svc", APP + 1)), "com.foo", SHELL));
    }

    @Test public void kernelThreadsNeverMatchButProveOtherUsersAreVisible() {
        assertFalse(AppProcesses.isProcessOf("", PKG));
        assertFalse(AppProcesses.isProcessOf("", ""));
        // kthreadd: an empty cmdline, owned by root
        assertEquals(Boolean.FALSE, AppProcesses.isRunning(procs(new Proc("", ROOT)), PKG, SHELL));
        assertNull(AppProcesses.isRunning(procs(new Proc("", ROOT)), "", SHELL));
    }

    @Test public void unreadableEntriesAreSkipped() {
        // exited since the listing, or hidden: no name, so neither a match nor proof of visibility
        assertEquals(Boolean.FALSE, AppProcesses.isRunning(procs(new Proc(null, -1),
                new Proc(null, APP), new Proc("/system/bin/init", ROOT)), PKG, SHELL));
        assertNull(AppProcesses.isRunning(procs(new Proc(null, APP), new Proc("byd_cam_daemon", SHELL)),
                PKG, SHELL));
    }

    @Test public void onlyOwnProcessesVisibleIsUnknown() {
        // hidepid: the pass reads our own processes only, so "not found" proves nothing
        List<Proc> own = procs(new Proc("byd_cam_daemon", SHELL), new Proc("sh", SHELL), new Proc("other", -1));
        assertNull(AppProcesses.isRunning(own, PKG, SHELL));
        assertEquals(Boolean.TRUE, AppProcesses.isRunning(own, "byd_cam_daemon", SHELL));
        assertNull(AppProcesses.isRunning(null, PKG, SHELL));
        assertNull(AppProcesses.isRunning(procs(), PKG, SHELL));
    }

    @Test public void readsArgvZeroOfEveryNumberedEntry() throws IOException {
        File proc = tmp.newFolder("proc");
        cmdline(proc, "1", "/system/bin/init\0second_stage\0");
        cmdline(proc, "2", "");                                     // kernel thread
        cmdline(proc, "1234", PKG + "\0\0\0\0\0\0");                // zygote child, padded
        cmdline(proc, "1240", PKG + ":" + repeat('x', 400) + "\0"); // longer than one read
        cmdline(proc, String.valueOf(OWN_PID), "byd_cam_daemon\0");
        assertTrue(new File(proc, "1300").mkdir());                 // exited: no cmdline
        cmdline(proc, "self", "com.example.self\0");                // not a pid
        Files.write(new File(proc, "uptime").toPath(), "1.0 2.0\n".getBytes(StandardCharsets.US_ASCII));
        Map<Integer, Integer> owners = new HashMap<>();
        owners.put(1, ROOT);
        owners.put(2, ROOT);
        owners.put(1234, APP);
        owners.put(1240, APP);
        owners.put(OWN_PID, SHELL);
        List<Integer> looked = new ArrayList<>();

        List<Proc> read = AppProcesses.read(proc, SHELL, OWN_PID, pid -> {
            looked.add(pid);
            return owners.getOrDefault(pid, -1);
        }, Long.MAX_VALUE);

        assertNotNull(read);
        assertEquals(6, read.size());
        List<String> names = new ArrayList<>();
        for (Proc p : read) names.add(p.name);
        assertTrue(names.contains("/system/bin/init"));
        assertTrue(names.contains(""));
        assertTrue(names.contains(PKG));
        assertTrue(names.contains("byd_cam_daemon"));
        assertTrue(names.contains(null));
        assertFalse(names.contains("com.example.self"));
        // owners are looked up for readable entries but our own, and only until another user's shows up
        assertFalse(looked.contains(1300));
        assertFalse(looked.contains(OWN_PID));
        int others = 0;
        for (int pid : looked) if (owners.get(pid) != SHELL) others++;
        assertEquals(1, others);

        assertEquals(Boolean.TRUE, AppProcesses.isRunning(read, PKG, SHELL));
        assertEquals(Boolean.FALSE, AppProcesses.isRunning(read, "com.example.gone", SHELL));
        assertEquals(Boolean.FALSE, AppProcesses.isRunning(read, "com.example", SHELL));
    }

    @Test public void hidepidListingIsUnknown() throws IOException {
        // hidepid=2: only our own pids are listed; ours shows as root's when it is not dumpable
        File invisible = tmp.newFolder("invisible");
        cmdline(invisible, String.valueOf(OWN_PID), "byd_cam_daemon\0");
        cmdline(invisible, "4100", "sh\0-c\0true\0");
        assertNull(AppProcesses.isRunning(AppProcesses.read(invisible, SHELL, OWN_PID,
                pid -> pid == OWN_PID ? ROOT : SHELL, Long.MAX_VALUE), PKG, SHELL));
        // hidepid=1: every pid is listed, but only our own can be read
        File unreadable = tmp.newFolder("unreadable");
        cmdline(unreadable, String.valueOf(OWN_PID), "byd_cam_daemon\0");
        assertTrue(new File(unreadable, "1").mkdir());
        assertTrue(new File(unreadable, "1234").mkdir());
        assertNull(AppProcesses.isRunning(AppProcesses.read(unreadable, SHELL, OWN_PID,
                pid -> ROOT, Long.MAX_VALUE), PKG, SHELL));
    }

    @Test public void unlistableOrSlowPassIsUnknown() throws IOException {
        assertNull(AppProcesses.read(new File(tmp.getRoot(), "missing"), SHELL, OWN_PID, pid -> ROOT,
                Long.MAX_VALUE));
        File proc = tmp.newFolder("slow");
        cmdline(proc, "1", "/system/bin/init\0");
        assertNull(AppProcesses.read(proc, SHELL, OWN_PID, pid -> ROOT, -1L));
    }

    @Test public void pidEntriesAreDigitsOnly() {
        assertEquals(1234, AppProcesses.pid("1234"));
        assertEquals(-1, AppProcesses.pid("self"));
        assertEquals(-1, AppProcesses.pid("12a"));
        assertEquals(-1, AppProcesses.pid(""));
        assertEquals(-1, AppProcesses.pid("1234567890"));
    }

    @Test public void argvZeroStopsAtTheFirstNul() throws IOException {
        File proc = tmp.newFolder("argv");
        byte[] buf = new byte[256];
        assertEquals(PKG, AppProcesses.argv0(cmdline(proc, "1", PKG + "\0--flag\0"), buf));
        assertEquals("", AppProcesses.argv0(cmdline(proc, "2", ""), buf));
        assertEquals(256, AppProcesses.argv0(cmdline(proc, "3", repeat('a', 300)), buf).length());
        assertNull(AppProcesses.argv0(new File(proc, "4/cmdline"), buf));
    }

    private static List<Proc> procs(Proc... p) {
        return p.length == 0 ? Collections.emptyList() : Arrays.asList(p);
    }

    private static File cmdline(File proc, String entry, String content) throws IOException {
        File dir = new File(proc, entry);
        assertTrue(dir.isDirectory() || dir.mkdir());
        File f = new File(dir, "cmdline");
        Files.write(f.toPath(), content.getBytes(StandardCharsets.ISO_8859_1));
        return f;
    }

    private static String repeat(char c, int n) {
        char[] out = new char[n];
        Arrays.fill(out, c);
        return new String(out);
    }
}
