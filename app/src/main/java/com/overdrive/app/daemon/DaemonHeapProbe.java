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
 * root instead: {@code hprof} writes {@code od_heap_<ms>.hprof}; {@code alloc <seconds>} (max
 * 120) turns on ART's recent-allocation tracker for that long and writes its DDMS "REAL" chunk
 * to {@code od_allocs_<ms>.bin}. Outputs are 0600. The request file is deleted first, so a
 * failed probe never repeats.
 */
final class DaemonHeapProbe {

    static final String REQUEST = "od_heap_probe.req";
    private static final int MAX_ALLOC_SECONDS = 120;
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
                    sampleAllocations(parseSeconds(request),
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

    static int parseSeconds(String cmd) {
        String[] parts = cmd.trim().split("\\s+");
        int seconds = 30;
        if (parts.length > 1) {
            try {
                seconds = Integer.parseInt(parts[1]);
            } catch (NumberFormatException ignored) {
                // keep the default
            }
        }
        return Math.max(1, Math.min(MAX_ALLOC_SECONDS, seconds));
    }

    private static void dumpHeap(File out) throws Exception {
        long start = System.nanoTime();
        android.os.Debug.dumpHprofData(out.getAbsolutePath());
        privatise(out);
        LOG.info("Heap probe: wrote " + out.getName() + " (" + out.length() / 1024 + " KB) in "
                + (System.nanoTime() - start) / 1_000_000 + " ms");
    }

    private static void sampleAllocations(int seconds, File out) throws Exception {
        Class<?> ddm = Class.forName("org.apache.harmony.dalvik.ddmc.DdmVmInternal");
        Method enable = ddm.getMethod("enableRecentAllocations", boolean.class);
        Method get = ddm.getMethod("getRecentAllocations");
        LOG.info("Heap probe: tracking allocations for " + seconds + " s");
        enable.invoke(null, true);
        byte[] chunk;
        try {
            Thread.sleep(seconds * 1000L);
            chunk = (byte[]) get.invoke(null);
        } finally {
            enable.invoke(null, false);
        }
        if (chunk == null) {
            LOG.warn("Heap probe: no allocation records");
            return;
        }
        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(chunk);
        }
        privatise(out);
        LOG.info("Heap probe: wrote " + out.getName() + " (" + chunk.length / 1024 + " KB)");
    }

    private static void privatise(File f) {
        f.setReadable(false, false);
        f.setWritable(false, false);
        f.setReadable(true, true);
        f.setWritable(true, true);
    }
}
