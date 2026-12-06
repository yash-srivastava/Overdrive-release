package com.overdrive.app.daemon;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.util.ScratchRoot;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Debug builds only: a heap dump or an allocation sample of this daemon on request, for memory
 * work on a car or emulator without restarting anything.
 *
 * <p>An app_process daemon has no ActivityThread, so {@code am dumpheap} cannot reach it and
 * ART's SIGUSR1 only forces a GC. Write one line into {@code od_heap_probe.req} in the scratch
 * root instead: {@code hprof} writes {@code od_heap_<ms>.hprof}; {@code alloc <seconds>} samples
 * ART's recent-allocation tracker over that many seconds (max 600) and writes the windows to
 * {@code od_allocs_<ms>.bin}. Outputs are 0600. The request file is deleted first, so a failed
 * probe never repeats.
 *
 * <p>ART keeps only the last 65,535 allocations, about 3 s of a driving daemon, so a long window
 * shows the last few seconds only. The sample therefore records a short window (1 s) every few
 * seconds (5 s) and keeps each one: {@code alloc 60} is twelve 1 s windows spread over a minute.
 * {@code alloc 60 window 500 every 2000} picks other spacing (ms). Each window says how long it
 * ran, so rates per second come out right, and a window that filled the tracker is marked.
 * The file is "ODA1", then per window: 'W', start (elapsedRealtime ms, long), length (ms, int),
 * chunk size (int), the DDMS "REAL" chunk.
 */
final class DaemonHeapProbe {

    static final String REQUEST = "od_heap_probe.req";
    private static final int MAX_ALLOC_SECONDS = 600;
    private static final int DEFAULT_WINDOW_MS = 1_000;
    private static final int DEFAULT_EVERY_MS = 5_000;
    private static final DaemonLogger LOG = DaemonLogger.getInstance("HeapProbe");
    private static final java.util.concurrent.atomic.AtomicBoolean BUSY =
            new java.util.concurrent.atomic.AtomicBoolean();

    private DaemonHeapProbe() {}

    /** Called on the memory-monitor thread every few seconds; a stat() when idle. */
    static void poll() {
        File req = new File(ScratchRoot.path(REQUEST));
        if (!req.isFile() || BUSY.get()) return;
        String cmd;
        try {
            cmd = new String(Files.readAllBytes(req.toPath()), StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            cmd = "";
        }
        if (!req.delete()) {
            LOG.warn("Heap probe request could not be deleted; ignoring it");
            return;
        }
        long now = System.currentTimeMillis();
        final String request = cmd;
        BUSY.set(true);
        // Own thread: an allocation sample sleeps, and the monitor thread runs other ticks.
        Thread worker = new Thread(() -> {
            try {
                if (request.equals("hprof")) {
                    dumpHeap(new File(ScratchRoot.path("od_heap_" + now + ".hprof")));
                } else if (request.startsWith("alloc")) {
                    sampleAllocations(AllocPlan.parse(request),
                            new File(ScratchRoot.path("od_allocs_" + now + ".bin")));
                } else {
                    LOG.warn("Heap probe: unknown request '" + request + "'");
                }
            } catch (Throwable t) {
                LOG.warn("Heap probe failed: " + t);
            } finally {
                BUSY.set(false);
            }
        }, "HeapProbe");
        worker.setDaemon(true);
        worker.start();
    }

    /** {@code alloc <seconds> [window <ms>] [every <ms>]}. */
    static final class AllocPlan {
        final int totalMs;
        final int windowMs;
        final int everyMs;

        AllocPlan(int totalMs, int windowMs, int everyMs) {
            this.totalMs = totalMs;
            this.windowMs = windowMs;
            this.everyMs = everyMs;
        }

        int windows() {
            return Math.max(1, (totalMs + everyMs - 1) / everyMs);
        }

        static AllocPlan parse(String cmd) {
            String[] parts = cmd.trim().split("\\s+");
            int seconds = 30;
            int window = DEFAULT_WINDOW_MS;
            int every = DEFAULT_EVERY_MS;
            if (parts.length > 1) seconds = parseInt(parts[1], seconds);
            for (int i = 2; i + 1 < parts.length; i += 2) {
                if (parts[i].equals("window")) window = parseInt(parts[i + 1], window);
                else if (parts[i].equals("every")) every = parseInt(parts[i + 1], every);
            }
            int total = Math.max(1, Math.min(MAX_ALLOC_SECONDS, seconds)) * 1000;
            window = Math.max(100, Math.min(window, total));
            every = Math.max(window, every);
            return new AllocPlan(total, window, every);
        }

        private static int parseInt(String s, int fallback) {
            try {
                return Integer.parseInt(s);
            } catch (NumberFormatException e) {
                return fallback;
            }
        }
    }

    private static void dumpHeap(File out) throws Exception {
        long start = System.nanoTime();
        android.os.Debug.dumpHprofData(out.getAbsolutePath());
        privatise(out);
        LOG.info("Heap probe: wrote " + out.getName() + " (" + out.length() / 1024 + " KB) in "
                + (System.nanoTime() - start) / 1_000_000 + " ms");
    }

    private static void sampleAllocations(AllocPlan plan, File out) throws Exception {
        Class<?> ddm = Class.forName("org.apache.harmony.dalvik.ddmc.DdmVmInternal");
        Method enable = ddm.getMethod("enableRecentAllocations", boolean.class);
        Method get = ddm.getMethod("getRecentAllocations");
        int windows = plan.windows();
        LOG.info("Heap probe: sampling allocations, " + windows + " window(s) of " + plan.windowMs
                + " ms every " + plan.everyMs + " ms");
        int capped = 0;
        long bytes = 4;
        try (java.io.DataOutputStream data = new java.io.DataOutputStream(
                new java.io.BufferedOutputStream(new FileOutputStream(out)))) {
            data.writeBytes("ODA1");
            for (int i = 0; i < windows; i++) {
                long windowStart = android.os.SystemClock.elapsedRealtime();
                byte[] chunk;
                // Re-enabling starts an empty tracker, so each window holds only its own records.
                enable.invoke(null, true);
                try {
                    Thread.sleep(plan.windowMs);
                    chunk = (byte[]) get.invoke(null);
                } finally {
                    enable.invoke(null, false);
                }
                int ran = (int) (android.os.SystemClock.elapsedRealtime() - windowStart);
                if (chunk != null) {
                    if (recordCount(chunk) >= 65_535) capped++;
                    data.writeByte('W');
                    data.writeLong(windowStart);
                    data.writeInt(ran);
                    data.writeInt(chunk.length);
                    data.write(chunk);
                    bytes += 17 + chunk.length;
                }
                long rest = windowStart + plan.everyMs - android.os.SystemClock.elapsedRealtime();
                if (i + 1 < windows && rest > 0) Thread.sleep(rest);
            }
        }
        privatise(out);
        LOG.info("Heap probe: wrote " + out.getName() + " (" + bytes / 1024 + " KB, " + windows
                + " window(s)" + (capped > 0 ? ", " + capped + " filled the tracker" : "") + ")");
    }

    /** Number of records in a DDMS "REAL" chunk (header byte 3-4). */
    static int recordCount(byte[] chunk) {
        if (chunk.length < 5) return 0;
        return ((chunk[3] & 0xff) << 8) | (chunk[4] & 0xff);
    }

    private static void privatise(File f) {
        f.setReadable(false, false);
        f.setWritable(false, false);
        f.setReadable(true, true);
        f.setWritable(true, true);
    }
}
