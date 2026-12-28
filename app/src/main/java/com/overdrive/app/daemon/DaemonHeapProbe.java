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
 * chunk size (int), the DDMS "REAL" chunk; then 'T', a count (int) and per thread its tid (int)
 * and name (UTF), so the records' thread ids can be named.
 *
 * <p>A sample is not free: while the tracker is on, every allocation records a stack under one
 * lock and waits out each GC's sweep of the records, so the whole daemon (main thread, BYD events,
 * the GL thread) stalls for seconds at a time, enough to trip the GL watchdog. So nothing samples
 * unasked: drives sample themselves only while {@link #DRIVE_ARM} exists in the scratch root.
 * Then, 5 and 15 minutes after the gear leaves P, a 60 s sample (1 s every 5 s) is written
 * gzip-compressed to {@code od_allocs_drive_<ms>_<5m|15m>.bin.gz}, stopping at
 * {@link #DRIVE_FILE_CAP_BYTES}; only the newest {@link #DRIVE_FILES_KEPT} are kept. Returning
 * to P first cancels the pending ones, and a sample whose arm file went away is skipped. The
 * request {@code drive} takes the same sample at once.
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
        if (!BUSY.compareAndSet(false, true)) {
            LOG.warn("Heap probe: request '" + request + "' ignored, another sample is running");
            return;
        }
        // Own thread: an allocation sample sleeps, and the monitor thread runs other ticks.
        Thread worker = new Thread(() -> {
            try {
                if (request.equals("hprof")) {
                    dumpHeap(new File(ScratchRoot.path("od_heap_" + now + ".hprof")));
                } else if (request.equals("drive")) {
                    // The sample a drive takes on its own, on request (to check it off the car).
                    driveSample("req");
                } else if (request.startsWith("alloc")) {
                    sampleAllocations(AllocPlan.parse(request),
                            new File(ScratchRoot.path("od_allocs_" + now + ".bin")), false, Long.MAX_VALUE);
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

    /** Counts what reaches the file, so a compressed sample can stop at its size cap. */
    private static final class CountingOutputStream extends java.io.FilterOutputStream {
        long count;

        CountingOutputStream(java.io.OutputStream out) {
            super(out);
        }

        @Override public void write(int b) throws java.io.IOException {
            out.write(b);
            count++;
        }

        @Override public void write(byte[] b, int off, int len) throws java.io.IOException {
            out.write(b, off, len);
            count += len;
        }
    }

    /** Writes the sample; stops adding windows once the file holds {@code capBytes}. Returns the windows kept. */
    private static int sampleAllocations(AllocPlan plan, File out, boolean gzip, long capBytes) throws Exception {
        Class<?> ddm = Class.forName("org.apache.harmony.dalvik.ddmc.DdmVmInternal");
        Method enable = ddm.getMethod("enableRecentAllocations", boolean.class);
        Method get = ddm.getMethod("getRecentAllocations");
        int windows = plan.windows();
        LOG.info("Heap probe: sampling allocations, " + windows + " window(s) of " + plan.windowMs
                + " ms every " + plan.everyMs + " ms");
        int capped = 0;
        int kept = 0;
        long bytes = 4;
        CountingOutputStream file = new CountingOutputStream(new FileOutputStream(out));
        java.io.OutputStream sink = gzip ? new java.util.zip.GZIPOutputStream(file, 64 * 1024) {
            { def.setLevel(java.util.zip.Deflater.BEST_SPEED); }
        } : file;
        try (java.io.DataOutputStream data = new java.io.DataOutputStream(
                new java.io.BufferedOutputStream(sink, 64 * 1024))) {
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
                    data.flush();
                    bytes += 17 + chunk.length;
                    kept++;
                }
                if (file.count >= capBytes) {
                    LOG.info("Heap probe: " + out.getName() + " reached its " + capBytes / (1024 * 1024)
                            + " MB cap after " + kept + " window(s)");
                    break;
                }
                long rest = windowStart + plan.everyMs - android.os.SystemClock.elapsedRealtime();
                if (i + 1 < windows && rest > 0) Thread.sleep(rest);
            }
            writeThreadNames(data);
        }
        privatise(out);
        LOG.info("Heap probe: wrote " + out.getName() + " (" + bytes / 1024 + " KB"
                + (gzip ? ", " + file.count / 1024 + " KB compressed" : "") + ", " + kept
                + " window(s)" + (capped > 0 ? ", " + capped + " filled the tracker" : "") + ")");
        return kept;
    }

    /** 'T', then each thread's tid and name, from /proc/self/task. */
    private static void writeThreadNames(java.io.DataOutputStream data) throws java.io.IOException {
        File[] tasks = new File("/proc/self/task").listFiles();
        java.util.List<String> rows = new java.util.ArrayList<>();
        if (tasks != null) {
            for (File task : tasks) {
                try {
                    int tid = Integer.parseInt(task.getName());
                    String name = new String(Files.readAllBytes(new File(task, "comm").toPath()),
                            StandardCharsets.UTF_8).trim();
                    rows.add(tid + "\n" + name);
                } catch (Exception gone) {
                    // the thread ended while listed
                }
            }
        }
        data.writeByte('T');
        data.writeInt(rows.size());
        for (String row : rows) {
            int split = row.indexOf('\n');
            data.writeInt(Integer.parseInt(row.substring(0, split)));
            data.writeUTF(row.substring(split + 1));
        }
    }

    // ---- Drive captures (debug builds) ----

    static final long[] DRIVE_CAPTURE_DELAYS_MS = {5 * 60_000L, 15 * 60_000L};
    static final String[] DRIVE_CAPTURE_LABELS = {"5m", "15m"};
    static final String DRIVE_PREFIX = "od_allocs_drive_";
    /** The opt-in for drive samples: an (empty) file of this name in the scratch root. */
    static final String DRIVE_ARM = "od_heap_probe.drive";
    static final int DRIVE_FILES_KEPT = 3;
    static final long DRIVE_FILE_CAP_BYTES = 24L * 1024 * 1024;
    private static final Object DRIVE_LOCK = new Object();
    private static java.util.concurrent.ScheduledExecutorService driveScheduler;
    private static final java.util.List<java.util.concurrent.ScheduledFuture<?>> PENDING =
            new java.util.ArrayList<>();
    private static boolean drivePending;

    /** CameraDaemon.onGearChanged: schedules the drive samples when the gear leaves P (debug builds, when armed). */
    static void onGear(int gear) {
        if (!com.overdrive.app.BuildConfig.DEBUG) return;
        synchronized (DRIVE_LOCK) {
            DriveStep step = driveStep(drivePending, gear, driveArmed());
            if (step == DriveStep.CANCEL) {
                for (java.util.concurrent.ScheduledFuture<?> f : PENDING) f.cancel(false);
                PENDING.clear();
                drivePending = false;
            } else if (step == DriveStep.SCHEDULE) {
                if (driveScheduler == null) {
                    driveScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "HeapProbeDrive");
                        t.setDaemon(true);
                        return t;
                    });
                }
                for (int i = 0; i < DRIVE_CAPTURE_DELAYS_MS.length; i++) {
                    final String label = DRIVE_CAPTURE_LABELS[i];
                    PENDING.add(driveScheduler.schedule(() -> driveCapture(label),
                            DRIVE_CAPTURE_DELAYS_MS[i], java.util.concurrent.TimeUnit.MILLISECONDS));
                }
                drivePending = true;
                LOG.info("Heap probe: gear left P, drive samples in 5 and 15 min");
            }
        }
    }

    enum DriveStep { NONE, SCHEDULE, CANCEL }

    /**
     * P cancels pending samples; R, N, D, M or S schedules them once per stay out of P, and only when
     * {@code armed}; other values change nothing.
     */
    static DriveStep driveStep(boolean pending, int gear, boolean armed) {
        if (gear == com.overdrive.app.monitor.GearMonitor.GEAR_P) return pending ? DriveStep.CANCEL : DriveStep.NONE;
        boolean drivingGear = gear >= com.overdrive.app.monitor.GearMonitor.GEAR_R
                && gear <= com.overdrive.app.monitor.GearMonitor.GEAR_S;
        return armed && drivingGear && !pending ? DriveStep.SCHEDULE : DriveStep.NONE;
    }

    /** Whether drive samples were asked for: {@link #DRIVE_ARM} exists (a stat(), once per gear change). */
    private static boolean driveArmed() {
        return new File(ScratchRoot.path(DRIVE_ARM)).isFile();
    }

    private static void driveCapture(String label) {
        if (!driveArmed()) {
            LOG.info("Heap probe: drive sample " + label + " skipped, no longer armed");
            return;
        }
        if (!BUSY.compareAndSet(false, true)) {
            LOG.warn("Heap probe: drive sample " + label + " skipped, another sample is running");
            return;
        }
        try {
            driveSample(label);
        } catch (Throwable t) {
            LOG.warn("Heap probe: drive sample " + label + " failed: " + t);
        } finally {
            BUSY.set(false);
        }
    }

    /** One drive sample (BUSY held): 60 s of 1 s windows, compressed and capped, then the oldest pruned. */
    private static void driveSample(String label) throws Exception {
        File out = new File(ScratchRoot.path(DRIVE_PREFIX + System.currentTimeMillis() + "_" + label + ".bin.gz"));
        sampleAllocations(new AllocPlan(60_000, DEFAULT_WINDOW_MS, DEFAULT_EVERY_MS), out, true,
                DRIVE_FILE_CAP_BYTES);
        File dir = out.getParentFile();
        String[] names = dir == null ? null : dir.list();
        for (String old : keepNewest(names, DRIVE_PREFIX, DRIVE_FILES_KEPT)) {
            if (new File(dir, old).delete()) LOG.info("Heap probe: deleted old drive sample " + old);
        }
    }

    /** The drive sample names to delete so that only the newest {@code keep} remain (names sort by time). */
    static java.util.List<String> keepNewest(String[] names, String prefix, int keep) {
        java.util.List<String> drive = new java.util.ArrayList<>();
        if (names != null) {
            for (String name : names) {
                if (name.startsWith(prefix) && name.endsWith(".bin.gz")) drive.add(name);
            }
        }
        // od_allocs_drive_<epoch ms>_...: the epoch has the same digit count for centuries.
        java.util.Collections.sort(drive);
        return drive.size() <= keep ? java.util.Collections.emptyList()
                : new java.util.ArrayList<>(drive.subList(0, drive.size() - keep));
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
