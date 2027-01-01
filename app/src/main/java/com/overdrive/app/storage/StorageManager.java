package com.overdrive.app.storage;

import com.overdrive.app.storage.removable.RemovableStorageFs;
import com.overdrive.app.util.RecordingSizeFormatter;

import android.os.Build;
import android.os.StatFs;
import android.util.Log;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * StorageManager - SOTA Storage Management for Overdrive
 * 
 * Manages recording and surveillance storage with:
 * - Dedicated directories under /storage/emulated/0/Overdrive/ (internal) or SD card
 * - Storage type selection: INTERNAL or SD_CARD for both recordings and surveillance
 * - Configurable size limits (100MB - 10000MB for SD card)
 * - Automatic cleanup of oldest files when limit is reached
 * - Event-driven cleanup (after each file save)
 * - Periodic background cleanup during long recordings
 * - Thread-safe operations
 * - SD card detection and availability monitoring
 * 
 * SOTA Cleanup Strategy:
 * 1. Pre-recording check - Reserve space before starting
 * 2. Post-file cleanup - Run after each file is closed/saved
 * 3. Periodic cleanup - Background task every 30 seconds during active recording
 * 
 * Storage Selection:
 * - Each storage type (recordings, surveillance) can independently use internal or SD card
 * - SD card paths are auto-discovered via BYD system properties or known mount points
 * - Graceful fallback to internal storage if SD card becomes unavailable
 */
public class StorageManager {
    private static final String TAG = "StorageManager";
    
    // Storage type enum
    public enum StorageType {
        INTERNAL,
        SD_CARD,
        USB
    }
    
    // Hybrid logger - uses DaemonLogger when running as daemon, android.util.Log otherwise
    private static boolean useDaemonLogger = false;
    private static com.overdrive.app.logging.DaemonLogger daemonLogger = null;
    
    /**
     * Enable daemon logging mode (call from daemon process).
     */
    public static void enableDaemonLogging() {
        useDaemonLogger = true;
        daemonLogger = com.overdrive.app.logging.DaemonLogger.getInstance(TAG);
    }
    
    private static void logInfo(String msg) {
        if (useDaemonLogger && daemonLogger != null) {
            daemonLogger.info(msg);
        } else {
            try { Log.i(TAG, msg); } catch (RuntimeException ignored) {}
        }
    }
    
    static void logWarn(String msg) {
        if (useDaemonLogger && daemonLogger != null) {
            daemonLogger.warn(msg);
        } else {
            try { Log.w(TAG, msg); } catch (RuntimeException ignored) {}
        }
    }
    
    private static void logError(String msg) {
        if (useDaemonLogger && daemonLogger != null) {
            daemonLogger.error(msg);
        } else {
            try { Log.e(TAG, msg); } catch (RuntimeException ignored) {}
        }
    }

    /**
     * Bounded {@link Process#waitFor()} — kills the child if it doesn't exit
     * within {@code timeoutMs}. Returns the exit code on clean exit, or
     * {@code -1} on timeout / interrupt. The vendored {@code sm} binary on
     * BYD ROMs has been observed to hang indefinitely when an SD/USB volume
     * is in a bad state (post-update with the slot empty, or with stale
     * mount table state after a SIGKILL'd vold helper). Without a timeout
     * here, the daemon's startup path blocked forever — see the
     * recovery-first comment in CameraDaemon.main().
     */
    private static int waitForBounded(Process p, long timeoutMs, String label) {
        try {
            if (p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                return p.exitValue();
            }
            logWarn(label + ": timed out after " + timeoutMs + "ms — killing child");
            p.destroyForcibly();
            // Give the kernel a moment to reap, but bound this too.
            try { p.waitFor(500, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
            return -1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            try { p.destroyForcibly(); } catch (Exception ignored) {}
            return -1;
        }
    }
    
    private static void logDebug(String msg) {
        if (useDaemonLogger && daemonLogger != null) {
            daemonLogger.debug(msg);
        } else {
            try { Log.d(TAG, msg); } catch (RuntimeException ignored) {}
        }
    }

    /** Result of {@link #readProcessLinesBounded}: drained output lines,
     *  whether the drain reached EOF before the deadline (complete), and the
     *  child's exit code ({@code -1} on drain timeout / reap timeout /
     *  interrupt). {@code complete == false} means {@code lines} may be a
     *  PREFIX of the real output — callers must not treat absence of a line
     *  as evidence of absence of a volume. */
    private static final class ProcessLines {
        final java.util.List<String> lines;
        final boolean complete;
        final int exitCode;

        ProcessLines(java.util.List<String> lines, boolean complete, int exitCode) {
            this.lines = lines;
            this.complete = complete;
            this.exitCode = exitCode;
        }
    }

    /**
     * Drain a child process's stdout (and optionally stderr) with a HARD
     * deadline on the whole read, then reap the child.
     *
     * <p>FIX (audit: SD-outage review, subprocess bounding): the `sm
     * list-volumes` / `sm mount` call sites used to run a bare
     * {@code readLine()} loop and only then call {@link #waitForBounded} —
     * so the timeout bounded the post-EOF wait, NOT the read. A vendored
     * {@code sm} that hangs mid-write without closing its pipe (observed on
     * BYD ROMs with a wedged vold) blocked the caller forever, and every one
     * of those callers holds {@code mountLock}. Same drain-thread idiom as
     * {@link #listFilesViaShellChecked}: on deadline we kill the child
     * (which EOFs the reader) and return whatever was drained, flagged
     * incomplete.
     *
     * @param drainTimeoutMs deadline for the whole output read. For commands
     *        whose output only appears at completion (sm mount) this must
     *        cover the command's own runtime.
     */
    private static ProcessLines readProcessLinesBounded(Process p, boolean includeStderr,
            long drainTimeoutMs, String label) {
        final java.util.List<String> lines =
            java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        Thread drain = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) lines.add(line);
            } catch (Exception ignored) {
                // Stream closed by destroyForcibly on timeout, or read error.
            }
            if (includeStderr) {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) lines.add("ERR: " + line);
                } catch (Exception ignored) {}
            }
        }, label + "-drain");
        drain.setDaemon(true);
        drain.start();
        boolean complete = false;
        try {
            drain.join(drainTimeoutMs);
            complete = !drain.isAlive();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        int exit;
        if (!complete) {
            logWarn(label + ": output drain exceeded " + drainTimeoutMs
                + "ms — killing child (partial output, " + lines.size() + " lines)");
            try { p.destroyForcibly(); } catch (Exception ignored) {}
            try { drain.join(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            exit = -1;
        } else {
            exit = waitForBounded(p, 2_000, label);
        }
        synchronized (lines) {
            return new ProcessLines(new java.util.ArrayList<>(lines), complete, exit);
        }
    }
    
    // Base directories for Overdrive files
    private static final String INTERNAL_BASE_DIR = "/storage/emulated/0/Overdrive";

    // Legacy paths from older app versions. Files here aren't written anymore
    // but they still count toward the user's configured limit and must be
    // reaped — otherwise a 500 MB limit can show 800 MB used in the UI.
    private static final String LEGACY_APP_FILES_DIR = RecordingDirectoryRegistry.LEGACY_BASE;

    // Subdirectories
    public static final String RECORDINGS_SUBDIR = "recordings";
    public static final String SURVEILLANCE_SUBDIR = "surveillance";
    public static final String PROXIMITY_SUBDIR = "proximity";
    public static final String TRIPS_SUBDIR = "trips";
    
    // Config file location
    private static final String CONFIG_FILE = com.overdrive.app.util.ScratchRoot.path("overdrive_config.json");

    // Persisted UUID of whichever public volume we've previously confirmed as
    // the SD card. Used as the first-class signal in classifyPublicVolume()
    // when the BYD vendor prop (sys.byd.mSdcardUuid) is empty. The vendor
    // prop is only populated WHILE the card is mounted on this firmware, so
    // during the unmount window between ACC OFF and our remount attempt the
    // prop returns "" and the major-number fallback was misclassifying the
    // bridged-SD (major 8, DEVNAME=sd*) as USB. Learning the FAT volume
    // serial from a previous successful cycle bridges the gap. File is
    // tiny (~10 bytes), atomic-write semantics not required because a stale
    // value still resolves to the same physical card.
    private static final String LEARNED_SD_UUID_FILE = com.overdrive.app.util.ScratchRoot.path("overdrive_sd_uuid");

    /**
     * Cross-process proof that CameraDaemon recently observed the configured
     * SD volume mounted and writable. AccSentryDaemon uses this pre-ACC-off
     * evidence before treating an unreliable vendor "SD absent" property as a
     * dead rail. The deadline spans four 15-second watchdog intervals so a
     * lease refreshed immediately before ACC-off is still valid at the first
     * ~30-second reactive-recovery decision.
     */
    private static final String SD_MOUNTED_LEASE_FILE =
            com.overdrive.app.util.ScratchRoot.path("overdrive_sd_mounted_lease");
    private static final long SD_MOUNTED_LEASE_MS = 60_000L;
    private static final long SD_MOUNTED_LEASE_FAILURE_LOG_INTERVAL_MS =
            5 * 60_000L;
    private static final Object SD_MOUNTED_LEASE_LOCK = new Object();
    private static long lastSdMountedLeaseFailureLogElapsedMs =
            -SD_MOUNTED_LEASE_FAILURE_LOG_INTERVAL_MS;
    
    // Default limits (in bytes)
    private static final long DEFAULT_RECORDINGS_LIMIT_MB = 500;
    private static final long DEFAULT_SURVEILLANCE_LIMIT_MB = 500;
    private static final long DEFAULT_PROXIMITY_LIMIT_MB = 500;
    private static final long DEFAULT_TRIPS_LIMIT_MB = 500;
    private static final long MIN_LIMIT_MB = 100;

    // Hard ceiling fallback used only when StatFs reports 0 (volume unmounted
    // at the moment of the read). Keeps the slider usable while we wait for a
    // refresh. Real cap comes from getEffectiveMaxLimitMb(type) below, which
    // pulls the live filesystem total minus a safety reserve.
    private static final long MAX_LIMIT_MB_FALLBACK = 100000;  // 100GB

    // Clamp ceiling for a limit whose external volume is not mounted (load and setters).
    // Must stay above any real card so an absent card never cuts the user's limit, and
    // small enough that the MB->bytes math (x 1024 x 1024) cannot overflow a long.
    private static final long UNMOUNTED_EXTERNAL_CEILING_MB = 1L << 30;  // 1 PB

    // NOTE (2026-06, per-category share removed): there used to be a
    // PER_CATEGORY_SHARE = 0.40 here that capped EACH category's slider max at
    // 40% of the volume so the four categories sharing one FS couldn't overcommit
    // it 4x. Product decision reversed that: a category's max should reflect the
    // REAL volume capacity, not volume/N — the artificial division confused users
    // (a 256 GB card showing a ~100 GB ceiling). The max is now the full usable
    // volume (getEffectiveMaxLimitMb → volumeCeilingMb). Overcommit is accepted but
    // made SAFE rather than impossible: each category is independently reaped to its
    // own limit, VOLUME_HEADROOM_MB stays reserved on every ceiling, and the
    // recorder pre-flight + ENOSPC fallback guarantee a writable floor. The sum of
    // configured limits CAN now exceed the disk; that's the user's choice and can't
    // cause data loss because retention + physical-space reserve still hold.

    // Reserve a small fraction of the volume so the encoder can never hit
    // ENOSPC mid-file from the user setting "max" on a near-empty disk.
    private static final long VOLUME_HEADROOM_MB = 256;
    
    // Periodic cleanup interval (30 seconds)
    private static final long CLEANUP_INTERVAL_SECONDS = 30;

    // Max anchor files to delete in a single BOUNDED-TRIM pass that runs WHILE the
    // encoder is writing. This caps SD-card I/O contention against the muxer's disk
    // writer — the historical full delete-burst (19 files / 118 MB at once) produced
    // a ~2.8 s mosaic+swap stall because the disk writer was starved by cleanup I/O.
    //
    // It also FIXES the convergence deadlock the old policy created: a continuous
    // recorder parks ~1.9 %% over its cap forever (one ~2-min/220 MB segment in every
    // ~120 s vs the cap), but the old defer gate only allowed a reap when usage was
    // >5 %% over, AND the deferred-drain only runs when the encoder is idle — which
    // never happens mid-drive. So in the 0–5 %% band nothing EVER reaped while driving
    // and the volume overflowed to ENOSPC. A small per-tick trim (every 30 s) keeps
    // the pool converging: 4 deletes/tick ≫ the ~1 segment/2-min inflow, and clears a
    // worst-case sub-5 %% backlog (≤5 %% of the cap ≈ a couple of segments) within a
    // tick or two, while staying ~5× under the known-bad burst size. Larger over-runs
    // (>5 %%, e.g. a big limit drop) bypass this and take the unbounded HARD reap.
    private static final int RECORDING_TRIM_MAX_FILES = 4;
    // Boot-reap budget. Large enough to converge a real migration backlog on its own
    // (the ticker may never start if daemon init throws), small enough that a
    // pathological volume can't turn startup into a multi-minute lock-held delete walk.
    private static final int STARTUP_TRIM_MAX_FILES = 64;
    // Sentinel for ensureSpace's delete budget: no per-pass cap. Used by idle reaps,
    // the boot reap, and the HARD over-limit emergency path (full reap down to limit).
    private static final int UNLIMITED_REAP = 0;

    // Free-space threshold (bytes) at which the periodic tick clears a stale
    // recordingsEnospcFallbackActive — the card must have at least one segment's
    // worth of room before we re-scope recordings retention back to the SD pool.
    // Set ABOVE the recorder's per-segment reserve (~100MB, see
    // resolveTargetWithEnospcFallback) so there is a hysteresis gap between the
    // set threshold (<100MB → latch) and this clear threshold (>=200MB → unlatch):
    // a volume sitting exactly at the boundary can't toggle the latch every tick.
    private static final long ENOSPC_FALLBACK_RECOVER_BYTES = 200L * 1024 * 1024;

    // Physical-volume free-space emergency reaper thresholds. These are
    // DISTINCT from the per-category caps. When a SHARED volume is physically
    // full but every category living on it is still UNDER its OWN cap — the cap
    // oversubscription case (Σ per-category caps > the card's real capacity, e.g.
    // recordings 100 GB + surveillance 20 GB + trips 0.8 GB ≈ 121 GB of caps on a
    // ~119 GB card) — the per-category reaper has nothing eligible (each category
    // compares only against its own cap, never the physical volume), the 90% wake
    // gate and REAP_DEFER both short-circuit, and the diskCritical/forceFull
    // override is unreachable. The volume then stays full forever and new segments
    // spill to internal via the ENOSPC fallback ("recordings on internal storage
    // even though SD is configured" + "periodic cleanup never frees space" — the
    // same single defect). This layer reaps the globally-oldest finalized clips on
    // the volume — ACROSS categories — until free space recovers, independent of
    // any per-category cap. FLOOR triggers the reap; TARGET is reaped down-to.
    // TARGET is well above ENOSPC_FALLBACK_RECOVER_BYTES (200 MB) so reaching it
    // also clears the stale internal-fallback latch in one shot instead of flapping
    // it around the 200 MB boundary every segment rotation. Both are additionally
    // clamped to a fraction of the volume total (see runPhysicalFreeSpaceEmergencyReap)
    // so a genuinely tiny card can never be reaped empty chasing an unreachable target.
    //
    // FIX (audit: SD-outage review, retention dead zone): the floor was a flat
    // 512 MB, and the field incident sat at 569 MB free — pinned in the dead
    // zone ABOVE the emergency floor while the per-category reaps had nothing
    // eligible (every category under its own oversubscribed cap), so nothing
    // ever freed space. The floor now scales with the volume: ~2 GB on the
    // ~119 GB fleet cards (a stalled card is caught while several full
    // segments of room remain, not 2.5 segments from ENOSPC), clamped to
    // [flat 512 MB … total/8] so a tiny card keeps the old behaviour and the
    // floor can never chase a large fraction of a small volume. TARGET keeps
    // a fixed 2:1 ratio above the floor (hysteresis — same reasoning as the
    // old 512 MB/1 GB pair, and still re-clamped to total/4 at the call site).
    private static final long PHYSICAL_FREE_EMERGENCY_FLOOR_BYTES = 512L * 1024 * 1024;   // minimum floor (tiny cards)
    private static final long PHYSICAL_FREE_EMERGENCY_FLOOR_FRACTION_DIVISOR = 60;        // ~1/60 of volume ≈ 2 GB on 119 GB
    private static final long PHYSICAL_FREE_EMERGENCY_FLOOR_MAX_DIVISOR = 8;              // floor never exceeds total/8

    /** Volume-scaled emergency floor: max(512 MB, total/60), capped at total/8.
     *  With total unreadable (0), degrades to the flat 512 MB minimum. */
    private static long physicalFreeEmergencyFloorBytes(long totalBytes) {
        long floor = PHYSICAL_FREE_EMERGENCY_FLOOR_BYTES;
        if (totalBytes > 0) {
            floor = Math.max(floor, totalBytes / PHYSICAL_FREE_EMERGENCY_FLOOR_FRACTION_DIVISOR);
            floor = Math.min(floor, totalBytes / PHYSICAL_FREE_EMERGENCY_FLOOR_MAX_DIVISOR);
            floor = Math.max(floor, PHYSICAL_FREE_EMERGENCY_FLOOR_BYTES);
        }
        return floor;
    }
    // Media categories the physical-free reaper evicts from. Trips (.jsonl.gz,
    // DB-backed, KB-to-low-MB scale) is intentionally excluded — it cannot
    // meaningfully relieve a full volume and would drag TripDatabase row
    // bookkeeping into the emergency path. Its own per-category reaper still runs.
    private static final String[] PHYSICAL_REAP_CATEGORIES = { "recordings", "surveillance", "proximity" };
    // Internal volume root used for on-volume file matching (mirrors internalScopedDirs).
    private static final String INTERNAL_VOLUME_ROOT = "/storage/emulated/0";
    // Max ANCHOR deletions per tick for the physical-free emergency reaper WHILE the
    // encoder is writing, so the burst of unlink syscalls can't starve the muxer's
    // disk writer (the historical 19-file burst caused a ~2.8 s eglSwap stall). 8
    // anchors (~1.7 GB of cam_/dvr_ clips) clears a from-near-zero → 1 GB target in
    // a single tick yet stays ~2.4× under the known-bad burst.
    private static final int PHYSICAL_REAP_MAX_FILES = 8;
    // Absolute idle ceiling on delete ATTEMPTS per tick (no encoder writer to starve,
    // so the muxer-protection cap above doesn't bind). Caps wasted work when the volume
    // is degenerate-unhealthy — read-only/EROFS remount, card pulled (free probe == 0),
    // transient StatFs 0 — where the no-progress loop-exit (free >= target) can never fire
    // because every delete frees nothing; without this the loop would fork a doomed `rm`
    // for the WHOLE pool while holding all three cleanup locks. A real full-volume reap
    // (deletes succeed) frees ~1.7 GB well before 64 anchors and exits via the free target.
    private static final int PHYSICAL_REAP_MAX_FILES_IDLE = 64;
    // Consecutive zero-free delete returns that flag a vanished/read-only volume (EROFS /
    // ENOENT make every unlink a no-op). After this many in a row, stop forking doomed
    // rm's and retry next tick rather than walking the rest of the pool.
    private static final int PHYSICAL_REAP_MAX_CONSEC_FAILS = 8;
    // Wall-clock ceiling on a SINGLE reapForPhysicalFreeSpace() invocation. The reaper
    // runs under the nested recordings→surveillance→proximity locks, and a degenerate
    // FUSE volume can make each deleteAnchorAndSidecars() fork an `rm` that blocks up to
    // 4 s (deleteFileViaShell waitForBounded). With the 8-attempt budget that is a ~32 s
    // worst-case lock hold for every surveillanceCleanupLock waiter (volume refresh, mount
    // watchdog). Bound the per-tick delete work to ~2 s; the reap simply resumes on the
    // next 30 s tick. This complements (does not replace) the file-count/consec-fail caps.
    private static final long PHYSICAL_REAP_MAX_LOCK_HOLD_MS = 2_000L;

    // Current limits
    // volatile: the cleanup thread reads these under the per-category cleanup
    // locks while settings/HTTP threads write them under configChangeLock — two
    // distinct monitors, so without volatile a write under one establishes no
    // happens-before for a read under the other (the enforced retention size).
    // Matches the cross-thread-visibility rationale on the storage-type fields below.
    private static volatile long recordingsLimitMb = DEFAULT_RECORDINGS_LIMIT_MB;
    private static volatile long surveillanceLimitMb = DEFAULT_SURVEILLANCE_LIMIT_MB;
    private static volatile long proximityLimitMb = DEFAULT_PROXIMITY_LIMIT_MB;
    private volatile long tripsLimitMb = DEFAULT_TRIPS_LIMIT_MB;
    
    // Storage type selection (SOTA: independent selection for recordings and surveillance)
    // volatile: read cross-thread (recorder pre-flight reconcile, size queries)
    // and written on settings/HTTP threads.
    private volatile StorageType recordingsStorageType = StorageType.INTERNAL;
    private volatile StorageType surveillanceStorageType = StorageType.INTERNAL;
    private volatile StorageType tripsStorageType = StorageType.INTERNAL;
    // True while the most recent recordings segment was redirected to internal
    // by the ENOSPC fallback because the configured EXTERNAL volume is
    // mounted-but-FULL. Distinct from the unmounted case (sdCardAvailable=false)
    // — a full-but-writable volume keeps its availability flag true, so without
    // this signal getActiveRecordingsStorageType() would still report the
    // external type and the "saving to internal" banner would never fire for
    // the very disk-full case the fallback exists to handle. Set/cleared by
    // resolveTargetWithEnospcFallback at each segment-target resolution; read by
    // getActiveRecordingsStorageType() so the existing UI banner surfaces it.
    private volatile boolean recordingsEnospcFallbackActive = false;

    // WRITE FAULT: a card can stay mounted (StatFs, canWrite fine) while every open
    // returns EIO (log_NPEYZRMQ). A writer's failed open + a failed write test latch
    // the volume; while latched every category on it writes to internal storage.
    private static final long WRITE_TEST_TIMEOUT_MS = 3_000L;
    private static final String WRITE_TEST_NO_ANSWER = "no answer within " + WRITE_TEST_TIMEOUT_MS / 1000 + " s";
    // Just after a mount a card can be briefly unwritable: failures must persist
    // this long (with gaps under RUN_GAP) before latching.
    private static final long WRITE_FAULT_MOUNT_SETTLE_MS = 60_000L;
    private static final long WRITE_FAULT_SETTLE_PERSIST_MS = 20_000L;
    private static final long WRITE_FAULT_RUN_GAP_MS = 60_000L;
    private static final long WRITE_FAULT_RETEST_MIN_MS = 60_000L;
    private static final long WRITE_FAULT_RETEST_MAX_MS = 10 * 60_000L;
    private static final long WRITE_FAULT_NOTIFY_GAP_MS = 60 * 60_000L;
    // A full card fails the write test too (ENOSPC); a 64 KB write failing with less
    // than this free is "full", not faulty — the ENOSPC fallback and the reaper own it.
    private static final long WRITE_FAULT_MIN_FREE_BYTES = 8L * 1024 * 1024;
    // Failing again this soon after a passing re-test = flaky: keep the backoff, alert.
    private static final long WRITE_FAULT_FLAP_WINDOW_MS = 30 * 60_000L;
    // A confirmed I/O fault gets a real remount (sm unmount, sm mount): per volume at most
    // two per WINDOW and GAP apart, since a hung reader stays dead either way.
    private static final long WRITE_FAULT_REMOUNT_GAP_MS = 30 * 60_000L;
    private static final long WRITE_FAULT_REMOUNT_WINDOW_MS = 6 * 60 * 60_000L;
    private static final long SM_UNMOUNT_TIMEOUT_MS = 10_000L;
    private static final long READER_REMOUNT_MS = 120_000L;
    private static final long READER_WAIT_MS = 30 * 60_000L;
    private static final long HOLDER_CHECK_TIMEOUT_MS = 3_000L;
    // A probe stuck in the kernel stays alive; the next one waits for it instead of piling up.
    private static final java.util.concurrent.atomic.AtomicReference<Thread> readProbeThread =
            new java.util.concurrent.atomic.AtomicReference<>();
    private static final java.util.concurrent.atomic.AtomicReference<Thread> holderCheckThread =
            new java.util.concurrent.atomic.AtomicReference<>();
    // "<boot_id> <sdLast> <sdPrev> <usbLast> <usbPrev>" in elapsedRealtime, so the budget survives a daemon restart.
    private static final String WRITE_FAULT_REMOUNT_FILE =
            com.overdrive.app.util.ScratchRoot.path("od_write_fault_remounts");
    private static final long WRITE_FAULT_DIAG_GAP_MS = 30 * 60_000L;
    private static final java.util.regex.Pattern WRITE_FAULT_IO_ERRNO =
            java.util.regex.Pattern.compile("\\bE(IO|ROFS|NOTCONN|NXIO|NODEV|SHUTDOWN)\\b");
    private static final java.util.regex.Pattern KERNEL_STORAGE_LINE = java.util.regex.Pattern.compile(
            "(?i)(\\busb|\\bscsi|\\bsd[a-z]?\\d*\\b|\\bmmc|exfat|vfat|fat-fs|blk_update_request"
            + "|i/o error|\\boffline\\b|over-current|\\bxhci|\\behci|\\buas\\b)");

    private static final class WriteFault {
        final String volumePath;      // the latch is void once the volume path changes
        final File testDir;
        volatile long retestAtMs;     // elapsedRealtime
        long retestDelayMs;           // under writeFaultLock
        boolean confirmed;            // user alerted for this latch; under writeFaultLock
        volatile String reason;       // the latest failed test's error, null if unknown
        boolean recoverySkipLogged;   // under writeFaultLock

        WriteFault(String volumePath, File testDir, long nowMs, long delayMs, boolean confirmed) {
            this.volumePath = volumePath;
            this.testDir = testDir;
            this.retestDelayMs = delayMs;
            this.retestAtMs = nowMs + delayMs;
            this.confirmed = confirmed;
        }
    }

    /** One in-flight write test per volume; a concurrent caller waits for its result. */
    private static final class WriteTest {
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        volatile boolean ran;
        volatile boolean ok;
        volatile long freeBytesOnFail = -1;  // measured in the test thread, so it stays bounded
        volatile String failure;             // the exception, e.g. "open failed: EROFS (Read-only file system)"
    }
    private static final int WRITE_TEST_PASS = 1, WRITE_TEST_FAIL = 0, WRITE_TEST_FULL = 2,
            WRITE_TEST_UNKNOWN = -1;

    private final Object writeFaultLock = new Object();
    private volatile WriteFault sdWriteFault = null;
    private volatile WriteFault usbWriteFault = null;
    // Per volume ([0] SD, [1] USB), under writeFaultLock: the unlatched failing run,
    // the last clear (flap detection) and the last alert.
    private final long[] writeFailFirstMs = new long[2];
    private final long[] writeFailLastMs = new long[2];
    private final long[] writeFaultClearedAtMs = new long[2];
    private final long[] writeFaultClearedDelayMs = new long[2];
    private final long[] writeFaultNotifiedAtMs = new long[2];
    private volatile long sdOnlineAtMs = 0;    // elapsedRealtime of the last came-online edge
    private volatile long usbOnlineAtMs = 0;
    private volatile long writeFaultRedirectLoggedAtMs = 0;
    private final AtomicBoolean writeFaultRetestInFlight = new AtomicBoolean(false);
    private final AtomicBoolean writeFaultRecoveryInFlight = new AtomicBoolean(false);
    private final long[] writeFaultDiagAtMs = new long[2];   // under writeFaultLock
    // Per volume, under writeFaultLock: the last two remounts that ran sm unmount, the last skip log.
    private final long[] writeFaultRemountAtMs = new long[2];
    private final long[] writeFaultRemountPrevAtMs = new long[2];
    private final long[] writeFaultRemountSkipLogAtMs = new long[2];
    private boolean writeFaultRemountLoaded = false;          // under writeFaultLock
    // "SD"/"USB" while that volume is being remounted: other mount callers fail fast.
    private volatile String writeFaultRemountClass = null;
    // Reader request count when the SD card was found stuck; -1 = not stuck. It stays frozen until a re-enumeration.
    private volatile long sdStuckAtRequests = -1;
    private volatile String sdStuckVolumeId;
    private volatile boolean sdStuckTold;                     // that only a restart is left
    private volatile boolean sdStuckWaitTold;                 // that the card comes back after the drive
    private volatile boolean readerStaysPowered;
    private volatile long readerWaitsSinceMs = -1;            // parked, but something else is in the way
    private final AtomicBoolean readerRestartRunning = new AtomicBoolean(false);
    private final SdReaderPowerCycle.Budget readerRestartBudget = new SdReaderPowerCycle.Budget();
    private final StuckCardRestart stuckCardRestart = new StuckCardRestart();   // the cleanup tick's
    private final AtomicBoolean stuckCardJobRunning = new AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicReferenceArray<WriteTest> writeTests =
            new java.util.concurrent.atomic.AtomicReferenceArray<>(2);

    // SD card state.
    // volatile: (re)assigned by discoverVolumes/ensureVolumeMounted on the
    // VolumeWatchdog + mount threads and read by unrelated threads (resolveActive
    // via reconcileRecordingOverride, isSdCardLikelyMounted). The volatile fence
    // gives those readers a happens-before edge to the mount-path writes; without
    // it a remount-completed write could stay invisible to the recorder thread.
    private volatile String sdCardPath = null;
    private volatile boolean sdCardAvailable = false;

    // USB state — flash drives mounted via OTG. Treated as a separate volume
    // class from SD because of how head-units enumerate them: SD sits behind
    // an mmc driver (Linux major 179), USB behind sd/SCSI (major 8/65/66/...).
    // Without this distinction SD-only discovery could latch onto a USB
    // stick when both are present. volatile for the same cross-thread reason
    // as the SD state fields above.
    private volatile String usbPath = null;
    private volatile boolean usbAvailable = false;
    
    // Singleton instance
    private static StorageManager instance;
    
    // Internal storage directories (always available)
    private File internalRecordingsDir;
    private File internalSurveillanceDir;
    private File internalProximityDir;
    private File internalTripsDir;
    
    // SD card directories (may be null if SD card not available).
    // volatile: initSdCardDirectories() (re)assigns / null-clears these on the
    // remount paths (watchdog + mount threads); resolveActive reads them from
    // other threads. NOT immutable-after-init — the volatile fence is what makes
    // a freshly-assigned dir visible to the recorder-side reader.
    private volatile File sdCardRecordingsDir;
    private volatile File sdCardSurveillanceDir;
    private volatile File sdCardProximityDir;
    private volatile File sdCardTripsDir;

    // USB directories (may be null if USB drive not available). volatile for the
    // same cross-thread remount-visibility reason as the SD directories above.
    private volatile File usbRecordingsDir;
    private volatile File usbSurveillanceDir;
    private volatile File usbProximityDir;
    private volatile File usbTripsDir;
    
    // Active directories (based on storage type selection).
    // Volatile because they're written by setters/watchdog threads (which
    // hold per-category cleanup locks during the assignment) and read by
    // unrelated readers (size queries, file-saved handlers, recorder
    // pre-flight) that may not hold the same lock. The previous design
    // shared a single cleanupLock that ordered all reads/writes; with
    // per-category locks the reads can land on a stale value without the
    // volatile fence.
    private volatile File recordingsDir;
    private volatile File surveillanceDir;
    private volatile File proximityDir;
    private volatile File tripsDir;
    
    // Background cleanup scheduler
    private ScheduledExecutorService cleanupScheduler;

    // ACC-OFF can race BYD's SD unmount/remount. Never do rehome I/O on the
    // capture path, and never hold surveillanceCleanupLock while copying/syncing.
    // Sentry keeps its existing two-hour window; other clips can wait through a head-unit restart.
    private static final long SURV_REHOME_MAX_WAIT_MS = 2L * 60 * 60_000L;
    private static final long CLIP_REHOME_MAX_WAIT_MS = 3L * 24 * 60 * 60_000L;
    // A recording's location and subtitle files are written after the clip itself.
    private static final long CLIP_REHOME_SETTLE_MS = 2L * 60_000L;
    private static final long TRIP_REHOME_SETTLE_MS = 2L * 60_000L;
    private static final long TRIP_REHOME_EXTRA_RESERVE_BYTES = 100L * 1024 * 1024;
    private static final int OLDER_TRIP_ATTEMPTS_PER_TICK = 4;
    private static final long SURV_REHOME_RETAIN_MS = 30L * 60_000L;
    private static final int SURV_REHOME_MAX_QUEUE = 128;
    // Older clips join a few at a time, so one that is saved meanwhile always finds room in the queue.
    private static final int OLDER_CLIPS_AT_ONCE = 4;
    private final java.util.concurrent.ConcurrentHashMap<String, Long> pendingSurveillanceFallbacks =
            new java.util.concurrent.ConcurrentHashMap<>();
    // The video has been published, but index insertion still needs retrying.
    // Never attempt another copy (nor overwrite the published file) in that state.
    private final java.util.concurrent.ConcurrentHashMap<String, String> publishedSurveillanceFallbacks =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final class RetainedSurveillanceSource {
        final String category;
        final File destination;
        final List<File> sidecars;
        // Epoch time, not elapsedRealtime: a marker file preserves the grace
        // deadline across ACC-cycle daemon restarts.
        final long eligibleAtMs;
        RetainedSurveillanceSource(String category, File destination, List<File> sidecars,
                                   long eligibleAtMs) {
            this.category = category;
            this.destination = destination;
            this.sidecars = new ArrayList<>(sidecars);
            this.eligibleAtMs = eligibleAtMs;
        }
    }
    private final java.util.concurrent.ConcurrentHashMap<String, RetainedSurveillanceSource>
            retainedSurveillanceSources = new java.util.concurrent.ConcurrentHashMap<>();
    private long lastSurveillanceRetainedScanMs;
    private long lastOlderTripScanMs;
    private final java.util.Map<String, Long> olderTripsRetryAfterMs = new java.util.HashMap<>();
    private long lastOlderClipScanMs;
    private final Set<String> olderClipsTried = new HashSet<>();
    // Touched only on the single-threaded scheduled worker; rotate after failures.
    private String lastSurveillanceFallbackAttempt = "";
    private final AtomicBoolean surveillanceFallbackWorkerStarted = new AtomicBoolean(false);
    private final ScheduledExecutorService surveillanceFallbackWorker =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "SurveillanceSdRehome");
                t.setDaemon(true);
                return t;
            });
    // Coalesces the card-space reap requested when a clip falls back off a full card.
    private final java.util.concurrent.atomic.AtomicBoolean earlyEmergencyReapQueued =
            new java.util.concurrent.atomic.AtomicBoolean();
    // Display-only: the newest surveillance clip went to internal because the card was full.
    private volatile boolean surveillanceEnospcRedirected;
    private final AtomicBoolean recordingActive = new AtomicBoolean(false);
    private final AtomicBoolean surveillanceActive = new AtomicBoolean(false);

    // Telemetry file of the trip currently being recorded, or null when no
    // trip is active. Cleanup and recovery both skip this exact path.
    private volatile String activeTripFilePath = null;

    // SOTA: Authoritative "encoder is mid-write" probe.
    //
    // The setRecordingActive / setSurveillanceActive booleans above track the
    // *user-facing* recording state, set by GpuMosaicRecorder.startRecording /
    // stopRecording. They are NOT a reliable signal for "is the disk writer
    // currently flushing packets to the SD card", because there's a real lag:
    //   - User starts recording → recordingActive=true. Encoder hasn't yet
    //     produced its first packet. Cleanup CAN safely run for ~100 ms.
    //   - User stops recording → recordingActive=false. Disk writer is still
    //     draining the muxer queue + finalising the moov atom (~50-200ms).
    //     A cleanup burst here corrupts the still-open file's footer write.
    //
    // The probe below points at HardwareEventRecorderGpu.isWritingToFile() —
    // the volatile flag set under startStopLock that goes true the moment the
    // muxer is constructed and false ONLY after closeEventRecording has
    // released it. Cleanup uses this to gate destructive deletes and avoid
    // contending with the realtime SD-card writes during an active recording.
    //
    // Default probe returns false so a stale binding never blocks cleanup
    // forever. PipelineDaemon installs the real probe after the encoder
    // exists; if the encoder is later released, the probe returns false
    // gracefully (HardwareEventRecorderGpu.isWritingToFile reads a volatile
    // field that's false when the recorder isn't holding a muxer).
    private volatile java.util.function.BooleanSupplier encoderWritingProbe = () -> false;
    /**
     * Set true the first time setEncoderWritingProbe wires a real probe. The
     * periodic cleanup loop early-returns until this flips, so the first
     * 30-second tick after daemon boot can't run un-gated against a default
     * fail-open probe (audit P1).
     */
    private final java.util.concurrent.atomic.AtomicBoolean probeWired =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    // Async cleanup executor (single thread to avoid concurrent cleanup)
    private final java.util.concurrent.ExecutorService asyncCleanupExecutor =
        // Background: file deletes must never preempt the disk writer's muxer writes under SD card I/O contention.
        Executors.newSingleThreadExecutor(com.overdrive.app.daemon.DaemonThreads.factory("StorageCleanupAsync", com.overdrive.app.daemon.DaemonThreads.Work.HOUSEKEEPING));

    // All MediaScanner indexing (startup catch-up + onFileSaved) runs here, one command at a
    // time: `am broadcast` holds a system_server Binder thread until the receiver finishes.
    private final ExecutorService mediaScanExecutor =
        Executors.newSingleThreadExecutor(com.overdrive.app.daemon.DaemonThreads.factory("StorageMediaScan", com.overdrive.app.daemon.DaemonThreads.Work.HOUSEKEEPING));
    private final Object broadcastMarkerLock = new Object();
    private volatile long lastBroadcastTimestampCache = 0L;

    interface ScanProcessStarter {
        Process start(String[] command) throws java.io.IOException;
    }

    private static final ScanProcessStarter DEFAULT_SCAN_PROCESS_STARTER =
        command -> new ProcessBuilder(command).redirectErrorStream(true).start();

    /**
     * The two indexing calls made in-process ({@link InProcessMediaIndex}); a throw means the shell runs it, and a
     * missing method or class means it runs for every later clip too.
     */
    interface MediaIndexer {
        /** @return false if the broadcast was sent but did not finish within {@code timeoutMs} */
        boolean scanBroadcast(String path, long timeoutMs) throws Exception;

        /** Inserts the video row unless the scan the broadcast started adds it within {@code scanWaitMs}. */
        void insertVideo(String path, long scanWaitMs) throws Exception;
    }

    interface MediaScanAction {
        boolean scan(File file);
    }

    interface WatermarkCheckpoint {
        void accept(long timestampMs);
    }

    private void enqueueMediaScan(Runnable task) {
        if (task == null || mediaScanExecutor.isShutdown()) return;
        // Gallery indexing is non-critical: while OverDrive steps back (BYD's camera view, the ACC-on start-up) it
        // waits, in order; the clip itself is already saved.
        com.overdrive.app.priority.ReversePriority.whenFree(() -> {
            if (mediaScanExecutor.isShutdown()) return;
            try {
                mediaScanExecutor.execute(task);
            } catch (RejectedExecutionException ignored) {
                // shutdown race: media indexing is best-effort
            }
        });
    }

    // Deferred-cleanup queue: when a save event fires while encoder is mid-
    // write, instead of running the delete burst we mark the directory as
    // "needs cleanup later". A polling pass on the same asyncCleanupExecutor
    // drains this set the next time encoderWritingProbe returns false. Without
    // this, a back-to-back recording/cleanup pattern would skip cleanup
    // forever and storage would grow past the limit.
    private final java.util.Set<String> deferredCleanupDirs =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    // ---------------- idle dirty-generation gate ----------------
    //
    // WHY (field incident): while PARKED at steady state, every 30s tick paid
    // sweepOrphanTempFiles (a full listing of every reapable dir) plus two
    // uncached FUSE walks (scopedSizeForCategory for recordings+surveillance),
    // and — whenever a category sat in the 90–100% band, which a converged
    // archive does permanently — a third full walk + sort inside ensureSpace
    // that then deleted nothing. On a ~51 GB archive one pass overran the 30s
    // period, so scheduleAtFixedRate ran the cleanup thread back-to-back
    // forever: sustained CPU (this thread + the FUSE daemon it hammers) with
    // zero bytes freed.
    //
    // FIX: cleanup state can only change through this class's own mutation
    // paths (file finalized, limit changed, storage type changed, mount /
    // fallback transition). Each of those bumps this generation counter; the
    // idle tick SKIPS the walks entirely unless the generation moved since the
    // last COMPLETED idle pass, a deferred drain is pending, disk is low
    // (StatFs-only probe), or the hourly backstop is due. The backstop bounds
    // staleness from anything that mutates storage without going through us
    // (adb push, other apps, MTP) — deliberately NOT FileObserver-based: on
    // these FUSE volumes inotify delivery is unreliable (listFiles() itself
    // returns null under daemon UID — see sweepOrphanTempFiles' shell
    // fallback), so an event-based signal would be false confidence.
    //
    // Compare-before-clear: the pass records the generation it STARTED with
    // and only marks it clean if it is unchanged when the pass COMPLETES — a
    // save landing mid-pass leaves the flag dirty so the next tick re-runs.
    // The reaper itself stays the deletion authority and still measures
    // uncached; this gate only decides WHETHER it runs, so the worst case of
    // a missed bump is delayed cleanup (bounded by the backstop), never a
    // wrong deletion. Recording-time behavior is untouched: the encoder-
    // writing branch keeps its existing bounded-trim path.
    //
    // State machine + semantics live in IdleCleanupGate (unit-tested).
    private final IdleCleanupGate idleCleanupGate =
        new IdleCleanupGate(IDLE_CLEANUP_BACKSTOP_MS);

    /** Hourly backstop: bounds staleness from mutations that bypass this class. */
    private static final long IDLE_CLEANUP_BACKSTOP_MS = 60 * 60 * 1000L;
    /** Same floor as the recording branch's diskCritical signal. */
    private static final long IDLE_LOW_DISK_FLOOR_BYTES = 200L * 1024 * 1024;

    /**
     * Mark storage state changed so the next idle cleanup tick runs a real
     * pass. Called from EVERY mutation path that can affect a category's size
     * or its effective limit: file-finalized hooks, limit setters, storage-
     * type setters, mount/unmount/fallback transitions, and post-finalization
     * sidecar writers (LocationSidecarWriter / SidecarGeoUpdater — sidecars
     * land AFTER the mp4's save hook fired, so they need their own bump).
     * Cheap (one atomic increment) and safe to over-call — a spurious bump
     * costs one extra bounded pass, never a wrong deletion.
     *
     * <p>Public because sidecar writers live outside this package; harmless
     * to call from any process (an app-process bump is never read — only the
     * daemon runs the cleanup scheduler).
     */
    public void markStorageDirty() {
        idleCleanupGate.markDirty();
        bumpPool(null);
    }

    /** {@link #markStorageDirty()} scoped to the pools that count {@code changed}; null = all. */
    public void markStorageDirty(File changed) {
        idleCleanupGate.markDirty();
        bumpPoolsForName(changed != null ? changed.getName() : null);
    }

    private void markStorageDirtyForPool(String category) {
        idleCleanupGate.markDirty();
        bumpPool(category);
    }

    /**
     * StatFs-only low-disk probe for the idle gate — O(1), no directory I/O.
     * Mirrors the recording branch's diskCritical semantics: min free across
     * every category's ACTIVE volume below the floor, or a 0-read on an
     * active EXTERNAL volume (unmounted/inaccessible). Internal 0-reads are
     * transient StatFs hiccups and don't latch, same as the recording branch.
     */
    private boolean isAnyActiveVolumeLowOnDisk() {
        Set<StorageType> activeTypes = new HashSet<>();
        activeTypes.add(activeTypeForCategory("recordings"));
        activeTypes.add(activeTypeForCategory("surveillance"));
        activeTypes.add(activeTypeForCategory("trips"));
        activeTypes.add(activeTypeForCategory("proximity"));
        for (StorageType t : activeTypes) {
            long f = freeBytesForType(t);
            if (f <= 0) {
                if (t == StorageType.SD_CARD || t == StorageType.USB) return true;
                continue;
            }
            if (f < IDLE_LOW_DISK_FLOOR_BYTES) return true;
        }
        return false;
    }

    private static final String DEFERRED_RECORDINGS = "recordings";
    private static final String DEFERRED_SURVEILLANCE = "surveillance";
    private static final String DEFERRED_TRIPS = "trips";

    // Per-category cleanup locks. The previous design used a single shared
    // monitor for every ensureXxxSpace / sweep / wipe call across all four
    // categories. That serialised unrelated work — most catastrophically,
    // the boot startup reap (which sweeps all four categories under the same
    // lock) blocked recorder.startRecording's pre-flight ensureRecordingsSpace
    // for the entire duration of the reap. On a USB drive with 1k+ recordings,
    // that's minutes of starvation, during which the user's drive is silently
    // not recorded (RecordingModeManager.activateMode calls pipeline.startRecording
    // synchronously and pins the manager monitor across the whole stall).
    //
    // Each category now owns its own monitor. Cross-category orchestrators
    // (runCleanup, the periodic ticker, the boot reap) take the locks one
    // category at a time so the windows of contention with per-recording calls
    // are bounded to a single category's walk.
    private final Object recordingsCleanupLock = new Object();
    private final Object surveillanceCleanupLock = new Object();
    private final Object proximityCleanupLock = new Object();
    private final Object tripsCleanupLock = new Object();
    // FIX (audit R8, LOW): serialize peer setStorageType calls so concurrent
    // HTTP threads don't interleave field writes / setOutputDir push /
    // stopRecording / saveConfig. setRecordingsStorageType, setSurveillanceStorageType,
    // and setTripsStorageType all take this lock.
    private final Object configChangeLock = new Object();

    /** Resolve the per-category lock by category key — used by helpers that
     *  receive the category as a string (drainDeferredCleanup, sweep helpers).
     *  Unknown keys map to {@code recordingsCleanupLock} as a safe default;
     *  callers should still validate the category. */
    private Object lockForCategory(String category) {
        switch (category) {
            case "recordings":  return recordingsCleanupLock;
            case "surveillance": return surveillanceCleanupLock;
            case "proximity":   return proximityCleanupLock;
            case "trips":       return tripsCleanupLock;
            default:            return recordingsCleanupLock;
        }
    }
    
    // SD card / USB mount watchdog (keeps the configured external volume
    // mounted during sentry mode). Single scheduler covers both classes —
    // each volume gets its own consecutive-failure counter so quiet-log
    // throttling is independent.
    private ScheduledExecutorService sdCardWatchdog;
    private static final long SD_WATCHDOG_INTERVAL_SECONDS = 15;
    // volatile: written by the VolumeWatchdog thread AND (on a successful ACC-ON
    // remount) by the AccOnRemount thread — see remountExternalOnAccOn. Without
    // volatile the watchdog may never observe the ACC-ON reset (no happens-before
    // between the two threads), leaving a stale failure streak. These gate only
    // log verbosity + remount eagerness, so the `++`/reset are not made atomic;
    // volatile is sufficient for the visibility that matters here.
    private volatile int sdWatchdogConsecutiveFailures = 0;
    private volatile int usbWatchdogConsecutiveFailures = 0;

    // Serializes the volume mount/discovery path. ensureVolumeMounted() and
    // discoverVolumes() fork `sm mount`/`sm list-volumes` and then commit the
    // (sdCardPath, sdCardAvailable) / (usbPath, usbAvailable) pairs as separate
    // volatile writes — group-atomic only against a single pass. Multiple
    // unsynchronized entrants (the 15s VolumeWatchdog, the ACC-OFF force-remount,
    // the constructor's StorageMountInit thread, ensureStorageReady, and now the
    // ACC-ON remount) could interleave into a torn commit — e.g. sdCardAvailable
    // =true with sdCardPath=null, which resolveActive() then treats as
    // "available but no dir" and silently falls back to internal for the whole
    // session (the phantom-unmount failure the discoverVolumes staging comment
    // guards a single pass against, but which staging alone can't stop across two
    // passes). This lock makes the whole mount/discovery critical section
    // single-entry. Lock ORDER: mountLock is always acquired OUTSIDE the
    // per-category cleanup locks — ensureVolumeMounted/discoverVolumes call
    // updateActiveDirectories() (which takes the cleanup locks) while holding
    // mountLock, and no cleanup-lock holder ever calls back into the mount path,
    // so the ordering is one-way and deadlock-free.
    //
    // ReentrantLock, not an intrinsic monitor (audit: daemon-restart loop —
    // "make the cancel real"). Monitor entry is NOT interruptible: a thread
    // parked on `synchronized` ignores interrupt() forever, which is exactly
    // how the probe-edge revocation's cancel could never land and escalated
    // to process recovery. ReentrantLock keeps the same reentrancy semantics
    // but lets the two high-traffic entry wrappers use BOUNDED, interruptible
    // acquisition (tryLock with timeout): a caller queued behind a slow mount
    // now gives up predictably instead of stacking 281s serial waits, and an
    // interrupt genuinely cancels the wait.
    private final java.util.concurrent.locks.ReentrantLock mountLock =
            new java.util.concurrent.locks.ReentrantLock();
    // Lock-acquisition budgets for the two wrappers. A mount pass's own
    // internals are bounded (~30-40s pathological worst case), so 30s of
    // queueing means one full predecessor pass — beyond that, report current
    // state and let the caller's retry machinery (watchdog / next tick) come
    // back. Discovery is cheaper and non-critical per-call: 10s.
    private static final long MOUNT_LOCK_ACQUIRE_TIMEOUT_MS = 30_000L;
    private static final long DISCOVERY_LOCK_ACQUIRE_TIMEOUT_MS = 10_000L;
    private static final int SD_WATCHDOG_MAX_VERBOSE_FAILURES = 5;  // Log verbosely for first 5 failures
    private static final int SD_WATCHDOG_QUIET_LOG_INTERVAL = 20;   // Then log every 20th attempt (~5 min)

    // Idempotency latch for the remount-FAILURE recovery push (forced
    // stopRecording + setOutputDir(internal) + RMM resync). The recovery is a
    // ONE-TIME transition action ("the configured external volume just went
    // away → move the live recorder to internal"). The watchdog re-probes every
    // SD_WATCHDOG_INTERVAL_SECONDS (15s), so without this latch a card that stays
    // unmounted (e.g. SD slot unpowered while parked with USB power off — the SD
    // shares the USB rail) re-runs the recovery on EVERY tick: it force-stops the
    // in-flight recording, re-pushes the same internal dir, and re-kicks RMM. A
    // continuous segment needs SEGMENT_DURATION_MS (120s) to finalize, so an
    // every-15s force-stop means NO segment ever completes — recording silently
    // produces zero files for the whole park. Latch true after the first recovery
    // and skip the disruptive push on subsequent failed ticks (mount RETRIES still
    // run; only the recorder-disturbing recovery is gated). Reset to false on a
    // successful remount so a card that returns and drops AGAIN recovers each
    // cycle. Per-rail so SD and USB latch independently.
    // volatile: written by the VolumeWatchdog thread AND (re-armed to false on a
    // successful ACC-ON remount) by the AccOnRemount thread. Non-volatile, the
    // watchdog could keep a cached `true` and SKIP the one-time recorder→internal
    // fallback recovery when the card drops AGAIN later in the drive — the
    // recorder would keep writing to the vanished SD path and no segment would
    // ever finalize (the zero-files-for-the-park failure this latch's re-arm
    // exists to prevent).
    private volatile boolean sdFallbackRecoveryDone = false;
    private volatile boolean usbFallbackRecoveryDone = false;

    // Rate-limit for the raw `sm list-volumes` diagnostic dump. The fingerprint
    // line (publicRows=N matchedRows=M) is cheap and stays at logInfo on every
    // failure; the multi-line raw output only re-prints when 5 minutes have
    // elapsed since the last dump. Without this, a multi-hour park with the
    // SD genuinely missing produces ~240 raw dumps/hour which floods cam_daemon.log.
    private long lastSmRawDumpAtMs = 0;
    private static final long SM_RAW_DUMP_INTERVAL_MS = 5 * 60_000;
    
    /**
     * Parse a storage-type string from persisted config. Anything that
     * doesn't match SD_CARD/USB falls back to INTERNAL — that includes
     * legacy configs and accidentally-truncated writes.
     */
    private static StorageType parseStorageType(String s) {
        if ("SD_CARD".equals(s)) return StorageType.SD_CARD;
        if ("USB".equals(s))     return StorageType.USB;
        return StorageType.INTERNAL;
    }

    /**
     * Coerce a configured storage type to {@code INTERNAL} when the
     * underlying volume isn't currently present. Per project spec, when the
     * user-selected external volume isn't available the runtime default is
     * always INTERNAL — never a "phantom" SD_CARD/USB whose path silently
     * resolves to internal at every read.
     *
     * <p>Does NOT overwrite the persisted preference (the persisted value
     * stays untouched in {@code overdrive_config.json}). On the next boot
     * with the volume re-attached, parseStorageType + normalizeStorageType
     * will return the user's original choice.
     */
    private StorageType normalizeStorageType(StorageType configured) {
        if (configured == StorageType.SD_CARD && !sdCardAvailable) return StorageType.INTERNAL;
        if (configured == StorageType.USB     && !usbAvailable)    return StorageType.INTERNAL;
        return configured;
    }

    private StorageManager() {
        // PASSIVE by design (audit: cleanup ran in the wrong process). This
        // singleton is constructed lazily by whichever process touches
        // getInstance() first — including the APP-UID UI process
        // (RecordingViewModel.updateStorageInfo). The constructor therefore
        // does resolution + idempotent directory setup ONLY: no mount
        // attempts, no reaping, no schedulers. All destructive / background
        // maintenance lives in startDaemonMaintenance(), which ONLY
        // CameraDaemon calls. Before this split, first UI touch fired the
        // startup reap in the app process: its per-category locks are
        // JVM-local (so it raced the daemon's reaper), and its post-delete
        // RecordingsIndex.removeByPath() ran against a daemon-UID-only H2
        // (swallowed failure → ghost rows until the next reconcile; see
        // RecordingsIndex's cross-UID warning).
        discoverVolumes();
        initDirectories();
        loadConfig();
        updateActiveDirectories();
    }

    // True once startDaemonMaintenance has run. Guards idempotency.
    private final java.util.concurrent.atomic.AtomicBoolean daemonMaintenanceStarted =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * Daemon-only startup maintenance: async mount attempts for configured-
     * but-missing external volumes, plus the one-shot startup reap.
     * MUST be called exactly once, by CameraDaemon, after getInstance() —
     * never from app-UID code (see the constructor comment). Idempotent:
     * a second call is a no-op.
     */
    public void startDaemonMaintenance() {
        if (!daemonMaintenanceStarted.compareAndSet(false, true)) {
            return;  // already started
        }
        // Even with no in-memory queue, a prior daemon may have published SD
        // copies then died before its 30-minute internal retention expired.
        startSurveillanceFallbackWorker();
        startRemovedVolumeWatch();

        // If config says SD/USB but it's not available, try to mount it on a
        // background thread. Even with the per-call timeouts in
        // ensureVolumeMounted, the worst-case is `sm list-volumes` (2s) +
        // `sm mount` (8s) + 10×500ms accessibility-poll = up to ~15s. Doing
        // that synchronously here used to wedge daemon startup whenever a
        // configured external volume was missing or in a bad state — which
        // is exactly the post-update scenario users hit (the updater's
        // pkill-9 of vold helpers can leave the volume marked-unmounted in
        // the kernel until the next ACC cycle).
        //
        // The startSdCardWatchdog() loop already retries failed mounts on a
        // schedule, so there's no value in blocking startup on a one-shot
        // attempt. Same logic for USB. updateActiveDirectories() is called
        // here AND inside ensureVolumeMounted on success, so consumers see
        // INTERNAL until/if the mount lands, then transparently switch.
        Runnable mountAttempt = () -> {
            try {
                if (!sdCardAvailable &&
                    (surveillanceStorageType == StorageType.SD_CARD ||
                     recordingsStorageType == StorageType.SD_CARD ||
                     tripsStorageType == StorageType.SD_CARD)) {
                    logInfo("SD card configured but not available - attempting mount (async)...");
                    ensureSdCardMounted(true, true);
                }
                if (!usbAvailable &&
                    (surveillanceStorageType == StorageType.USB ||
                     recordingsStorageType == StorageType.USB ||
                     tripsStorageType == StorageType.USB)) {
                    logInfo("USB configured but not available - attempting mount (async)...");
                    ensureUsbMounted(true);
                }
            } catch (Exception e) {
                logWarn("Async mount attempt failed: " + e.getMessage());
            }
        };
        new Thread(mountAttempt, "StorageMountInit").start();

        // One-shot startup reap. If the user lowered the limit, switched
        // storage type, or upgraded from a legacy build, the inactive +
        // legacy locations may be holding orphan files that count toward
        // the limit. Reap them once at boot so the UI total agrees with
        // the configured limit before any new event fires the per-save
        // cleanup. Async — don't block daemon startup.
        //
        // Each ensureXxxSpace call self-acquires its own per-category lock,
        // so this loop holds no lock between categories. That matters: on a
        // first-recording-after-boot path the recorder calls
        // ensureRecordingsSpace(100MB) under recordingsCleanupLock; if we
        // held a single shared lock across the entire reap, that pre-flight
        // would block until the boot reap finished walking every category.
        // On a USB volume with thousands of clips, that's the difference
        // between recording the user's drive and silently losing it.
        asyncCleanupExecutor.execute(() -> {
            try {
                sweepOrphanTempFiles();
                // Bounded: on the boot after proximity joined the recordings pool, a
                // device that was legally under BOTH old caps can be far over the
                // single new one, and an unbounded reap would delete that whole
                // backlog in one burst while the daemon is still starting. The budget
                // is generous rather than per-tick-sized because this must still
                // converge on its own — if a throw later in daemon main() prevents
                // startPeriodicCleanup(), there is no ticker to finish the job.
                ensureRecordingsSpaceBounded(STARTUP_TRIM_MAX_FILES);
                ensureSurveillanceSpace(0);
                // NOT ensureProximitySpace: it now reaps the shared recordings pool
                // UNBOUNDED, which would undo the pacing above. Proximity's dirs are
                // already covered by the bounded recordings call.
                ensureTripsSpace(0);
            } catch (Exception e) {
                logWarn("Startup reap failed: " + e.getMessage());
            }
        });
    }

    /**
     * True when the candidate is the in-flight trip telemetry file. Also
     * matches the ".tmp" sibling so an interrupted atomic write of the same
     * trip is never reaped.
     */
    private boolean isProtectedTripFile(File candidate) {
        String protectedPath = activeTripFilePath;
        if (protectedPath == null || candidate == null) {
            return false;
        }
        String candidatePath = candidate.getAbsolutePath();
        return protectedPath.equals(candidatePath)
                || protectedPath.equals(candidatePath + ".tmp")
                || candidatePath.equals(protectedPath + ".tmp");
    }

    /**
     * Delete orphan {@code .mp4.tmp} and {@code .broken} files left behind by
     * abnormal daemon exits (SIGKILL, OOM, ACC-cycle kill mid-recording).
     *
     * <p>Only the close path renames {@code .mp4.tmp → .mp4}; if the daemon
     * dies before the rename, the {@code .tmp} sits forever — counted by the
     * filesystem but invisible to the events UI. On BYD head-units where
     * the daemon is regularly killed by ACC cycles, these accumulate until
     * the SD card fills.
     *
     * <p>Conservative policy: only delete files older than {@code TEMP_FILE_GRACE_MS}
     * (10 minutes) so we never race a recording in flight. Anything younger
     * is assumed to belong to a live recording on a sibling daemon process.
     *
     * <p>Sweeps surveillance, proximity, and recordings dirs (current + legacy
     * locations).
     */
    private void sweepOrphanTempFiles() {
        final long graceMs = 10 * 60 * 1000L;
        final long cutoff = System.currentTimeMillis() - graceMs;
        int deleted = 0;
        long bytesFreed = 0;

        java.util.HashSet<String> seenPaths = new java.util.HashSet<>();
        // Surveillance one-entry hop leftovers: removed after the category lock is released.
        List<File> hopLeftovers = new ArrayList<>();
        for (String category : new String[]{"recordings", "surveillance", "proximity", "trips"}) {
            String[] partials = partialExtensionsForCategory(category);
            if (partials.length == 0) continue;
            // Take this category's lock for its iteration only — releases
            // between categories so a slow USB walk in "recordings" doesn't
            // block ensureSurveillanceSpace fired by a concurrent event save.
            synchronized (lockForCategory(category)) {
                for (File dir : getReapableDirs(category)) {
                    if (dir == null) continue;
                    String path = dir.getAbsolutePath();
                    if (!seenPaths.add(path)) continue;
                    if (!RemovableStorageFs.isDirectory(dir)) continue;
                    File[] files = RemovableStorageFs.listFiles(dir, (d, name) -> isSweptPartial(category, name, partials));
                    if (files == null) {
                        // FUSE-bridged SD/USB returns null under daemon UID 2000.
                        // Without this fallback the entire external dir is skipped,
                        // so .mp4.tmp/.broken partials accumulate on the card forever:
                        // the size gate (getDirectoriesTotalSize) counts their bytes
                        // and the ensureSpace reaper only walks primary-extension
                        // anchors, so they're counted-but-unreapable and the SD folder
                        // parks permanently over its limit. Shell-ls then filter to
                        // the partial extensions in-process (listFilesViaShell takes
                        // no filter).
                        File[] all = listFilesViaShell(dir);
                        if (all == null || all.length == 0) continue;
                        java.util.List<File> matched = new java.util.ArrayList<>();
                        for (File f : all) {
                            if (isSweptPartial(category, f.getName(), partials)) matched.add(f);
                        }
                        files = matched.toArray(new File[0]);
                    }
                    if (files == null) continue;
                    for (File f : files) {
                        // Don't unlink a still-being-written trip file in case
                        // the recorder uses an atomic ".jsonl.gz.tmp → .jsonl.gz"
                        // rename and the in-flight file is the .tmp.
                        if (isProtectedTripFile(f) || isParkedClip(f)) {
                            continue;
                        }
                        if (com.overdrive.app.surveillance.SegmentRecovery.isPending(f)) continue;
                        if (f.getName().endsWith(".mp4.tmp.jnl") && RemovableStorageFs.exists(new File(f.getPath().substring(
                                0, f.getPath().length() - ".jnl".length())))) {
                            continue;  // goes with its .mp4.tmp
                        }
                        if (RemovableStorageFs.lastModified(f) > cutoff) continue;  // grace window
                        if ("surveillance".equals(category) && isShortHopName(f.getName())) {
                            hopLeftovers.add(f);
                            continue;
                        }
                        long size = RemovableStorageFs.length(f);
                        boolean ok = RemovableStorageFs.delete(f);
                        if (!ok) ok = deleteFileViaShell(f);
                        if (ok) {
                            deleted++;
                            bytesFreed += size;
                            if (f.getName().endsWith(".mp4.tmp")) {
                                RemovableStorageFs.delete(new File(f.getPath() + ".jnl"));
                            }
                        } else {
                            logWarn("Orphan tmp delete failed: " + f.getAbsolutePath());
                        }
                    }
                }
            }
        }
        // Re-checked under the hop lock (a clip may park there meanwhile), never under a cleanup lock.
        for (File f : hopLeftovers) {
            long size = RemovableStorageFs.length(f);
            boolean ok = deleteHopLeftover(f, cutoff);
            if (ok) {
                deleted++;
                bytesFreed += size;
            }
        }
        if (deleted > 0) {
            // These partials (.mp4.tmp/.broken/.json.tmp) ARE counted by the
            // reported size, so freeing them must invalidate the reporting cache
            // or the storage card keeps showing the bytes we just reclaimed.
            invalidateCategorySizeCache(null);
            logInfo("Orphan tmp sweep: deleted " + deleted + " files, "
                    + (bytesFreed / 1024) + " KB freed");
        }
    }
    
    public static synchronized StorageManager getInstance() {
        if (instance == null) {
            instance = new StorageManager();
        }
        return instance;
    }

    
    // ==================== SD Card Discovery ====================
    
    /**
     * SOTA: Mount SD card if unmounted.
     * Uses Android's StorageManager (sm) command to mount public volumes.
     * 
     * @return true if SD card is now mounted, false otherwise
     */
    public boolean ensureSdCardMounted() {
        return ensureSdCardMounted(false);
    }
    
    /**
     * SOTA: Mount SD card, optionally forcing a remount.
     * Uses Android's StorageManager (sm) command to mount public volumes.
     *
     * @param force If true, always attempt to mount even if already mounted
     * @return true if SD card is now mounted, false otherwise
     */
    public boolean ensureSdCardMounted(boolean force) {
        return ensureVolumeMounted("SD", force, false);
    }

    /**
     * As {@link #ensureSdCardMounted(boolean)}; with {@code retryUnreadable}
     * it also asks vold to re-read a card it marked unmountable (back-off
     * applies). Only for background callers: the retry takes seconds.
     */
    public boolean ensureSdCardMounted(boolean force, boolean retryUnreadable) {
        return ensureVolumeMounted("SD", force, retryUnreadable);
    }

    /**
     * Mount USB drive (or remount if stale). Mirror of ensureSdCardMounted
     * for the USB volume class.
     */
    public boolean ensureUsbMounted() {
        return ensureUsbMounted(false);
    }

    public boolean ensureUsbMounted(boolean force) {
        return ensureVolumeMounted("USB", force, false);
    }

    /**
     * Generic mount-or-remount for a specific volume class (SD or USB).
     * Walks {@code sm list-volumes all}, classifies each public volume by
     * underlying block-device major number (see classifyPublicVolume), and
     * mounts the first one matching the requested class. Updates the
     * corresponding {@code <class>Path} / {@code <class>Available} fields
     * + initializes per-class directories on success.
     *
     * @param targetClass "SD" or "USB"
     * @param force       attempt even if already mounted (for remount cases)
     */
    private boolean ensureVolumeMounted(String targetClass, boolean force, boolean retryUnreadableSd) {
        if (targetClass.equals(writeFaultRemountClass) && !mountLock.isHeldByCurrentThread()) {
            logDebug("ensureVolumeMounted(" + targetClass + "): being remounted after a write fault"
                + " — reporting not-mounted");
            return false;
        }
        // Serialize the whole mount/discovery critical section against the
        // watchdog / ACC-OFF / ACC-ON / constructor entrants (see mountLock).
        // Reentrant: the body calls discoverVolumes(), whose wrapper re-acquires
        // the same intrinsic lock — Java monitors are reentrant, so that's safe.
        boolean sdBeforeLive, usbBeforeLive, result;
        String sdPathBefore, usbPathBefore;
        // BOUNDED + INTERRUPTIBLE acquisition (audit: make the cancel real).
        // Queued entrants used to park uninterruptibly behind a slow mount
        // — serial stacking produced the observed 281s worst case, and an
        // interrupt() from the probe-edge revocation could never land.
        //
        // On timeout/interrupt, return FALSE — never the cached availability
        // flag. The cache can be stale-true (the canonical failure state:
        // system unmounted the card, flag never cleared), and this method's
        // contract is "the volume IS mounted now"; a caller acting on a
        // stale true would point work at a dead volume. False is the
        // conservative truth ("not confirmed mounted"), and every caller
        // already handles it: the watchdog re-ticks, ensureStorageReady
        // falls back to internal, the setters refuse the type change.
        boolean lockHeld = false;
        try {
            if ("SD".equals(targetClass) && !retryUnreadableSd) {
                // An on-demand SD pass (a clip start) doesn't wait out a
                // background retry of an unreadable card: it would find the
                // card unmounted anyway, and if the retry lands the
                // came-online path re-points writers to it.
                int lock = lockUnlessSdRetryStarts(mountLock, () -> unreadableSdRetryRunning,
                        MOUNT_LOCK_ACQUIRE_TIMEOUT_MS, 250L);
                if (lock == LOCK_SKIPPED_FOR_RETRY) {
                    logDebug("ensureVolumeMounted(SD): vold is re-reading an unreadable card"
                        + " — reporting not-mounted");
                    return false;
                }
                lockHeld = lock == LOCK_ACQUIRED;
            } else {
                lockHeld = mountLock.tryLock(
                    MOUNT_LOCK_ACQUIRE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logWarn("ensureVolumeMounted(" + targetClass + "): interrupted while waiting for"
                + " mountLock — cancelled, reporting not-mounted");
            return false;
        }
        if (!lockHeld) {
            logWarn("ensureVolumeMounted(" + targetClass + "): mountLock not acquired within "
                + MOUNT_LOCK_ACQUIRE_TIMEOUT_MS + "ms (another mount/discovery pass in"
                + " progress) — reporting not-mounted");
            return false;
        }
        try {
            // A destructive SD operation owns the card, not this shared lock.
            // USB mounts must still work while `sm format` is running.
            if ("SD".equals(targetClass) && sdCardFormatActive) return false;
            // LIVE pre-call accessibility, NOT the cached flag (audit:
            // stale-true remounts missed notification). In the canonical
            // failure state the system unmounted the card while
            // sdCardAvailable stayed true — a flag-based before/after sees a
            // successful remount as true→true and never notifies. The
            // bounded probe (circuit-broken when wedged) captures the truth:
            // stale-true + dead path reads as "was offline", so the remount
            // registers as a recovery.
            sdPathBefore = sdCardPath;
            usbPathBefore = usbPath;
            sdBeforeLive = sdCardAvailable && sdCardPath != null && isPathLikelyMounted(sdCardPath);
            usbBeforeLive = usbAvailable && usbPath != null && isPathLikelyMounted(usbPath);
            result = ensureVolumeMountedLocked(targetClass, force, retryUnreadableSd);
        } finally {
            unreadableSdRetryRunning = false;  // only the lock holder sets it
            mountLock.unlock();
        }
        // Centralized unavailable→mounted transition notify (audit: mount
        // notification not comprehensive). Every mount path — startup
        // StorageMountInit, watchdog, ACC-OFF/ON remounts, on-demand
        // ensureStorageReady, proximity/surveillance trigger mounts,
        // refreshSdCard — funnels through this wrapper or discoverVolumes(),
        // so detecting the availability flip HERE covers them all without
        // per-call-site plumbing. Fired OUTSIDE mountLock: the watcher
        // refresh does I/O and requestReconcile is coalesced+async, neither
        // belongs inside the mount critical section.
        notifyIfVolumeCameOnline(sdBeforeLive, usbBeforeLive, sdPathBefore, usbPathBefore,
            "ensureVolumeMounted(" + targetClass + ")");
        return result;
    }

    /**
     * Fire the recordings-index storage-change hook iff SD or USB
     * transitioned offline→online across a mount/discovery pass, OR its
     * mount path CHANGED (uuid swap across a remount — same flag, different
     * content root; the index must rescan either way). "Before" is the
     * caller's LIVE pre-pass accessibility snapshot; "after" reads the
     * just-committed volatile fields, which every commit point verified with
     * an accessibility probe. Transitions are rare (physical insert /
     * remount / vold catch-up), so this stays silent on the overwhelmingly
     * common no-change paths — the 15s watchdog tick and per-request
     * discovery refreshes cost nothing extra.
     */
    private void notifyIfVolumeCameOnline(boolean sdBeforeLive, boolean usbBeforeLive,
                                          String sdPathBefore, String usbPathBefore,
                                          String reason) {
        boolean sdCameOnline = !sdBeforeLive && sdCardAvailable;
        boolean usbCameOnline = !usbBeforeLive && usbAvailable;
        boolean sdMoved = sdBeforeLive && sdCardAvailable
                && sdCardPath != null && !sdCardPath.equals(sdPathBefore);
        boolean usbMoved = usbBeforeLive && usbAvailable
                && usbPath != null && !usbPath.equals(usbPathBefore);
        if (sdCameOnline || sdMoved) {
            unreadableSdRetry.reset();  // a later drop starts the back-off over
            sdUnreadableVolumeId = null;
            sdStuckAtRequests = -1;
        }
        if (sdCameOnline || usbCameOnline || sdMoved || usbMoved) {
            if (sdCameOnline || sdMoved) onVolumeOnlineForWriteFault(StorageType.SD_CARD);
            if (usbCameOnline || usbMoved) onVolumeOnlineForWriteFault(StorageType.USB);
            if ((sdCameOnline || sdMoved) && daemonMaintenanceStarted.get()) {
                publishSdMountedLease();
            }
            StringBuilder what = new StringBuilder();
            if (sdCameOnline) what.append("SD came online");
            if (sdMoved) what.append(what.length() > 0 ? ", " : "").append("SD path changed");
            if (usbCameOnline) what.append(what.length() > 0 ? ", " : "").append("USB came online");
            if (usbMoved) what.append(what.length() > 0 ? ", " : "").append("USB path changed");
            notifyRecordingsIndexOfStorageChange(reason + ": " + what);
            // Post-mount recording migration (mount-direction symmetry with
            // the watchdog FAILURE branch and setRecordingsStorageType, both
            // of which already force-stop a live session to move it). If the
            // configured recordings volume just came online while an RMM
            // CONTINUOUS/DRIVE session is path-latched on the internal
            // fallback (ACC-ON won the async-mount race), finalize the
            // current segment and roll the session over. Riding THIS hook —
            // not the watchdog tick — covers every mount path uniformly:
            // ACC-ON/OFF remounts, the media-event receiver's refresh,
            // on-demand ensureStorageReady, and both watchdogs. The "moved"
            // edges are included for the uuid-swap remount, where a session
            // previously failed over to internal without an offline→online
            // flip ever being observed.
            if (sdCameOnline || sdMoved) {
                maybeMigrateActiveRecordingToExternal(StorageType.SD_CARD, reason);
                requestInterruptedClipRecovery(StorageType.SD_CARD);
            }
            if (usbCameOnline || usbMoved) {
                maybeMigrateActiveRecordingToExternal(StorageType.USB, reason);
                requestInterruptedClipRecovery(StorageType.USB);
            }
            StorageType survType = surveillanceStorageType;
            if ((survType == StorageType.SD_CARD && (sdCameOnline || sdMoved))
                    || (survType == StorageType.USB && (usbCameOnline || usbMoved))) {
                maybeMoveSurveillanceToExternal(reason, SURV_MOVE_STABLE_MS + RECORDING_MIGRATION_SETTLE_MS,
                        RECORDING_MIGRATION_RETRY_WINDOW_MS);
            }
        }
    }

    /**
     * One interrupted-clip recovery pass over a volume that is back (mounted again, or taking
     * writes again): the orphan sweep spares its journaled {@code .mp4.tmp} files only while
     * their recovery is pending. The folders come from the mount path, as initVolumeDirectories
     * builds them: some mount paths fire the edge before those fields are set. None while the
     * volume refuses writes (the rebuild would fail and count as tried); clearing it asks again.
     */
    private void requestInterruptedClipRecovery(StorageType type) {
        if (!daemonMaintenanceStarted.get()) return;
        boolean sd = type == StorageType.SD_CARD;
        com.overdrive.app.surveillance.SegmentRecovery.requestVolumePass(sd ? "SD card" : "USB drive", () -> {
            String root = sd ? sdCardPath : usbPath;
            if (!(sd ? sdCardAvailable : usbAvailable) || root == null || isWriteFaulted(type)) {
                return java.util.Collections.<File>emptyList();
            }
            File base = new File(root, "Overdrive");
            return java.util.Arrays.asList(new File(base, SURVEILLANCE_SUBDIR),
                    new File(base, PROXIMITY_SUBDIR), new File(base, RECORDINGS_SUBDIR));
        });
    }

    // ============ Post-mount internal→external recording migration ============

    /**
     * Serializes the settle-delayed migration worker: a mount flap that fires
     * two online edges back-to-back must not run two concurrent
     * stop+reactivate cycles against the shared recorder. Cleared in the
     * worker's finally; the handler itself is idempotent (a repeat run sees
     * the output already external and skips), so the latch is purely an
     * efficiency/serialization guard, not a correctness one.
     */
    private final java.util.concurrent.atomic.AtomicBoolean recordingMigrationInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * Delay before the worker's FIRST evaluation. Two reasons: (1) the
     * online edge can fire from discoverVolumes() BEFORE the same pass has
     * run initSd/UsbDirectories + updateActiveDirectories (refreshSdCard
     * orders discovery first), so the per-class dir fields are often not
     * committed yet at edge time; (2) pipeline.stopRecording() joins encoder
     * threads — heavy work that must not run on the mount/broadcast caller's
     * thread. This delay is a fast-path nicety only, NOT the correctness
     * mechanism — the retry loop below is what actually rides out a slow
     * directory init.
     */
    private static final long RECORDING_MIGRATION_SETTLE_MS = 1_500L;

    /**
     * Retry cadence for TRANSIENT skips (see
     * {@link RecordingStorageMigrationPolicy#isRetryableSkip}). The online
     * edge is one-shot: nothing re-fires it when directory initialization
     * for the freshly-mounted card commits a few seconds later (observed up
     * to ~5s on FUSE-bridged volumes, and the init runs AFTER the
     * discovery-driven edge). A single-shot check would consume the edge and
     * strand the session on internal for the whole drive, so the worker
     * re-evaluates the FULL gate set live on this cadence until it reaches a
     * terminal decision or the window closes.
     */
    private static final long RECORDING_MIGRATION_RETRY_INTERVAL_MS = 2_500L;

    /**
     * Hard ceiling on how long one edge's worker keeps re-evaluating. Sized
     * an order of magnitude above the worst observed directory-init latency
     * so a genuinely-ready card always converges, while a genuinely broken
     * one (probe failing every attempt) stops burning bounded write probes
     * after this window. Later starts resolve the live directory themselves,
     * and the recurring watchdog/media paths emit a fresh edge on the next
     * real transition.
     */
    private static final long RECORDING_MIGRATION_RETRY_WINDOW_MS = 45_000L;

    /**
     * Spawn the migration worker for {@code onlineType} if the cheap
     * pre-filters pass. The worker evaluates the full gate set
     * ({@link RecordingStorageMigrationPolicy}) live on a bounded retry loop:
     * first attempt after a short settle, then every
     * {@link #RECORDING_MIGRATION_RETRY_INTERVAL_MS} while the decision is a
     * TRANSIENT skip (directory init still committing, session mid-start),
     * exiting on MIGRATE (action performed), any terminal skip, or the
     * {@link #RECORDING_MIGRATION_RETRY_WINDOW_MS} deadline.
     *
     * <p>Coalescing: one worker per edge burst. A new online edge landing
     * while a worker is in flight is safely subsumed — the worker re-reads
     * ALL state (config, pipeline, resolve, probe) on every attempt, so it
     * observes whatever the newer edge changed.
     */
    private void maybeMigrateActiveRecordingToExternal(final StorageType onlineType,
                                                       final String reason) {
        // Passive (UI-process) instances must never touch the daemon
        // pipeline — same guard as the index notify above.
        if (!daemonMaintenanceStarted.get()) {
            return;
        }
        if (onlineType != StorageType.SD_CARD && onlineType != StorageType.USB) {
            return;
        }
        // Cheap config pre-filter before spawning a worker; re-checked live
        // on every attempt (the user can switch types meanwhile).
        if (recordingsStorageType != onlineType) {
            return;
        }
        if (!recordingMigrationInFlight.compareAndSet(false, true)) {
            logDebug("Recording migration (" + reason + "): worker already in flight — coalescing");
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                final long deadline = System.currentTimeMillis()
                        + RECORDING_MIGRATION_RETRY_WINDOW_MS;
                long sleepMs = RECORDING_MIGRATION_SETTLE_MS;
                int attempt = 0;
                while (true) {
                    Thread.sleep(sleepMs);
                    attempt++;
                    RecordingStorageMigrationPolicy.Decision decision =
                            runExternalRecordingMigration(onlineType, reason, attempt);
                    if (decision == RecordingStorageMigrationPolicy.Decision.MIGRATE) {
                        return;  // action performed inside
                    }
                    if (!RecordingStorageMigrationPolicy.isRetryableSkip(decision)) {
                        return;  // terminal for this edge — logged inside
                    }
                    if (System.currentTimeMillis() >= deadline) {
                        logInfo("Recording migration (" + reason + "): retry window ("
                            + (RECORDING_MIGRATION_RETRY_WINDOW_MS / 1000) + "s) exhausted after "
                            + attempt + " attempts (last=" + decision
                            + ") — giving up on this edge; later starts resolve the live dir themselves");
                        return;
                    }
                    sleepMs = RECORDING_MIGRATION_RETRY_INTERVAL_MS;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                logWarn("Recording migration (" + reason + ") failed: " + t.getMessage());
            } finally {
                recordingMigrationInFlight.set(false);
            }
        }, "RecStorageMigration");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * Evaluate the migration gates against LIVE state and, on MIGRATE, roll
     * the internal-fallback session over to the configured external volume.
     *
     * <p>Action order matters and mirrors setRecordingsStorageType / the
     * watchdog failure branch:
     * <ol>
     *   <li>{@code recorder.setOutputDir(external)} FIRST — whichever start
     *       consumes the one-shot override next (our forced reactivation or
     *       any racing start) lands external. reconcileRecordingOverride
     *       keeps a live external override unchanged at consumption.</li>
     *   <li>{@code pipeline.stopRecording()}, NOT recorder.stopRecording():
     *       the wrapper-only stop leaves pipeline.currentMode pinned at
     *       NORMAL_RECORDING and RMM's activate would short-circuit on
     *       isNormalRecordingMode() and never consume the override
     *       (audit R7 rationale at setRecordingsStorageType).</li>
     *   <li>{@code rmm.forceModeReactivation(...)} — drive the restart NOW.
     *       An ordinary resyncFromHardware kick is suppressed by the 5s
     *       segment-rotation grace the stop just stamped and would defer the
     *       restart to a later 30s tick while burning a wedge-budget slot.</li>
     * </ol>
     * Costs ≈ one segment-second of footage, the same accepted tradeoff as
     * every other forced-migration path.
     *
     * <p><b>Two-phase evaluation (TOCTOU across the write probe).</b> The
     * bounded write probe — the policy's last gate — can take up to ~3.5s on
     * a sick volume (liveness probe + touch-probe budgets). Mode, ownership
     * and path state read BEFORE the probe can therefore be stale by the
     * time it passes: an ACC bounce or mode flip during the probe can hand
     * the shared recorder to a surveillance event or a manual session, and a
     * stale MIGRATE would then stop the NEW session. So: phase 1 evaluates
     * with the real probe (which must run before anything is stopped);
     * on MIGRATE, phase 2 RE-READS every input fresh and re-evaluates with
     * the probe result carried over — the action then uses only the fresh
     * references, shrinking the check-to-stop window from probe-length
     * seconds to microseconds. If the resolved target itself changed during
     * the probe, the carried-over probe result proves nothing about the new
     * target: report the target unavailable (retryable) so the next attempt
     * probes the right directory.
     *
     * @return the policy decision for this attempt, so the caller's retry
     *         loop can distinguish transient skips (worth re-evaluating
     *         within the edge's window) from terminal ones. MIGRATE means
     *         the action sequence was performed.
     */
    private RecordingStorageMigrationPolicy.Decision runExternalRecordingMigration(
            StorageType onlineType, String reason, int attempt) {
        // Live re-check: configured type may have changed since the edge.
        if (recordingsStorageType != onlineType) {
            logDebug("Recording migration (" + reason + "): configured type is now "
                + recordingsStorageType + " — skipping");
            return RecordingStorageMigrationPolicy.Decision
                    .SKIP_ONLINE_VOLUME_NOT_CONFIGURED_TARGET;
        }

        // ── PHASE 1: evaluate with the real bounded write probe ──────────
        final MigrationState probed = new MigrationState(onlineType);
        // Writability is a LAZY supplier the policy invokes only after every
        // other gate has passed: mount liveness alone (StatFs on the volume
        // root) cannot prove the recordings DIRECTORY accepts writes (perms
        // reset, RO remount, dir-level FUSE wedge) — and discovering that
        // only after stopping a healthy internal recording would trade
        // working footage for none. Reuse the pipeline's bounded touch-probe
        // (the exact pre-flight the restarted recording must pass anyway),
        // behind the cheap liveness check so an obviously dead volume never
        // burns the probe's timeout.
        java.util.function.BooleanSupplier externalWritable = () ->
            probed.externalDir != null && probed.volumePath != null
                && isPathLikelyMounted(probed.volumePath)
                && probed.pipeline != null
                && probed.pipeline.isStorageWriteReady(probed.externalDir);

        RecordingStorageMigrationPolicy.Decision decision =
            evaluateMigrationState(probed, externalWritable);
        if (decision != RecordingStorageMigrationPolicy.Decision.MIGRATE) {
            // First attempt and terminal decisions at info (one line per
            // edge documents why the session was left alone); intermediate
            // transient retries at debug so a slow init doesn't spam.
            String skipMsg = "Recording migration (" + reason + ") attempt " + attempt
                + ": " + decision + " (rmmMode=" + probed.rmmMode
                + ", activePath=" + probed.activePath + ")";
            if (attempt == 1 || !RecordingStorageMigrationPolicy.isRetryableSkip(decision)) {
                logInfo(skipMsg);
            } else {
                logDebug(skipMsg);
            }
            return decision;
        }

        // ── PHASE 2: post-probe confirm — re-read EVERYTHING fresh ───────
        if (recordingsStorageType != onlineType) {
            logInfo("Recording migration (" + reason + "): configured type changed to "
                + recordingsStorageType + " during the write probe — standing down");
            return RecordingStorageMigrationPolicy.Decision
                    .SKIP_ONLINE_VOLUME_NOT_CONFIGURED_TARGET;
        }
        final MigrationState fresh = new MigrationState(onlineType);
        // The probe validated ONE directory. If the resolve now yields a
        // different one (volume path swap mid-probe), that validation is
        // worthless for the new target — retryable, so the next attempt
        // probes the right directory.
        if (fresh.externalDir == null || probed.externalDir == null
                || !fresh.externalDir.getAbsolutePath()
                        .equals(probed.externalDir.getAbsolutePath())) {
            logInfo("Recording migration (" + reason + "): resolved target changed during "
                + "the write probe (" + (probed.externalDir != null
                        ? probed.externalDir.getAbsolutePath() : "null")
                + " -> " + (fresh.externalDir != null
                        ? fresh.externalDir.getAbsolutePath() : "null")
                + ") — will re-probe on the next attempt");
            return RecordingStorageMigrationPolicy.Decision.SKIP_EXTERNAL_TARGET_UNAVAILABLE;
        }
        // Same target — carry the just-proven probe result over instead of
        // re-running it (re-probing would only reopen the window this
        // confirm pass exists to close).
        RecordingStorageMigrationPolicy.Decision confirmed =
            evaluateMigrationState(fresh, () -> true);
        if (confirmed != RecordingStorageMigrationPolicy.Decision.MIGRATE) {
            logInfo("Recording migration (" + reason + ") attempt " + attempt
                + ": state changed during the write probe — standing down (" + confirmed
                + ", rmmMode=" + fresh.rmmMode + ", activePath=" + fresh.activePath + ")");
            return confirmed;
        }

        logInfo("Recording migration (" + reason + ") attempt " + attempt
            + ": configured " + onlineType
            + " came online while the active session is path-latched on internal ("
            + fresh.activePath + ") — finalizing segment and rolling over to "
            + fresh.externalDir.getAbsolutePath());

        // Act on the FRESH references only (the phase-1 ones are as old as
        // the probe). MIGRATE from the fresh evaluation guarantees
        // fresh.pipeline / fresh.recorder are non-null.
        fresh.recorder.setOutputDir(fresh.externalDir);
        try {
            fresh.pipeline.stopRecording();
        } catch (Throwable t) {
            logWarn("Recording migration (" + reason + "): pipeline.stopRecording threw: "
                + t.getMessage() + " — proceeding to reactivation");
        }
        if (fresh.rmm != null) {
            try {
                fresh.rmm.forceModeReactivation("storage-migration:" + reason);
            } catch (Throwable t) {
                logWarn("Recording migration (" + reason + "): forceModeReactivation threw: "
                    + t.getMessage() + " — RMM resync ticker will recover on a later tick");
            }
        }
        return RecordingStorageMigrationPolicy.Decision.MIGRATE;
    }

    /**
     * One coherent read of every input the migration policy consumes, taken
     * at construction time. Both evaluation phases build one of these so the
     * gate inputs and the references the action later uses are the SAME
     * generation — the point of the phase-2 re-read is that nothing here is
     * older than microseconds when {@code stopRecording} fires.
     */
    private final class MigrationState {
        final com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline;
        final com.overdrive.app.recording.RecordingModeManager rmm;
        final com.overdrive.app.surveillance.GpuMosaicRecorder recorder;
        final com.overdrive.app.recording.RecordingModeManager.Mode rmmMode;
        final boolean rmmOwnsSession;
        final boolean normalRecordingMode;
        final boolean recording;
        final String activePath;
        final String internalRootPath;
        final File externalDir;
        final String volumePath;

        MigrationState(StorageType onlineType) {
            pipeline = com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
            rmm = com.overdrive.app.daemon.CameraDaemon.getRecordingModeManager();
            recorder = (pipeline != null) ? pipeline.getRecorder() : null;
            com.overdrive.app.surveillance.HardwareEventRecorderGpu encoder =
                (recorder != null) ? recorder.getEncoder() : null;
            rmmMode = (rmm != null) ? rmm.getCurrentMode()
                    : com.overdrive.app.recording.RecordingModeManager.Mode.NONE;
            // Only CONTINUOUS/DRIVE sessions are restartable by RMM. A manual
            // /api/start session or a proximity event clip would be stopped
            // but never restarted — the policy refuses those
            // (SKIP_SESSION_NOT_RMM_OWNED).
            rmmOwnsSession =
                rmmMode == com.overdrive.app.recording.RecordingModeManager.Mode.CONTINUOUS
                    || rmmMode == com.overdrive.app.recording.RecordingModeManager.Mode.DRIVE_MODE;
            normalRecordingMode = pipeline != null && pipeline.isNormalRecordingMode();
            recording = recorder != null && recorder.isRecording();
            // The encoder's ACTUAL open-file path — NOT
            // getActiveRecordingsStorageType(), which flips to the external
            // type the moment the volume is available even while the open
            // file remains internal.
            activePath = (encoder != null) ? encoder.getCurrentOutputPath() : null;
            File internalRoot = internalRecordingsDir;
            internalRootPath = (internalRoot != null) ? internalRoot.getAbsolutePath() : null;
            // Resolve the external target the same way the recording-start
            // path will. resolveActive falls back to internal when the
            // volume/dir is missing — require it to have resolved AS the
            // configured type.
            ResolvedDir resolvedTarget = resolveActive(onlineType,
                internalRecordingsDir, sdCardRecordingsDir, usbRecordingsDir, "recordings");
            // A card latched as refusing writes is not a target until its re-test clears it.
            externalDir = (resolvedTarget.resolved == onlineType && !isWriteFaulted(onlineType))
                    ? resolvedTarget.dir : null;
            volumePath = (onlineType == StorageType.SD_CARD) ? sdCardPath : usbPath;
        }
    }

    /** Feed one {@link MigrationState} generation through the policy. */
    private RecordingStorageMigrationPolicy.Decision evaluateMigrationState(
            MigrationState state, java.util.function.BooleanSupplier externalWritable) {
        return RecordingStorageMigrationPolicy.evaluate(
            true /* configured-target edge — gated by caller + live re-checks */,
            state.normalRecordingMode,
            state.rmmOwnsSession,
            state.recording,
            state.activePath,
            state.internalRootPath,
            (state.externalDir != null) ? state.externalDir.getAbsolutePath() : null,
            externalWritable);
    }

    // ============ Continuous sentry session stranded on internal ============

    /** One move worker at a time; every attempt re-reads all state. */
    private final java.util.concurrent.atomic.AtomicBoolean surveillanceMoveInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    // A session left on internal survives the card dropping again; one moved onto it would not.
    // So the card must stay mounted and fault-free this long before a session moves onto it.
    private static final long SURV_MOVE_STABLE_MS = 5 * 60_000L;
    // After a move whose segment could not be opened, wait this long (or for a remount/fault clear).
    private static final long SURV_MOVE_FAIL_COOLDOWN_MS = 30 * 60_000L;
    private volatile long survMoveFailedAtMs = 0;  // elapsedRealtime the failed move was armed
    private volatile String survMoveFailedTarget = null;

    /**
     * Continuous segment listener hook. Cheap: acts only when the new segment opened on internal
     * while the configured SD/USB is mounted (an absent card is handled by its online edge).
     */
    public void onContinuousSegmentStarted(File segment) {
        File internal = internalSurveillanceDir;
        if (segment == null || internal == null
                || !internal.getAbsolutePath().equals(segment.getParent())) {
            return;
        }
        StorageType type = surveillanceStorageType;
        boolean mounted = (type == StorageType.SD_CARD && sdCardAvailable)
                || (type == StorageType.USB && usbAvailable);
        // One attempt per rotation: the next rotation is the retry.
        if (mounted) maybeMoveSurveillanceToExternal("segment-rotation", RECORDING_MIGRATION_SETTLE_MS, 0);
    }

    private volatile long survMoveLoggedAtMs = 0;  // elapsedRealtime of the last "stays on internal" line

    /**
     * A continuous sentry session keeps the folder it started in, so one that opened on internal
     * (card late after a restart, full, or refusing writes) stays there all park. Move its next
     * segment to the configured SD/USB once that is usable, retrying for {@code retryWindowMs}.
     */
    private void maybeMoveSurveillanceToExternal(final String reason, final long firstDelayMs,
                                                 final long retryWindowMs) {
        if (!daemonMaintenanceStarted.get()) return;
        StorageType type = surveillanceStorageType;
        if (type != StorageType.SD_CARD && type != StorageType.USB) return;
        if (!surveillanceMoveInFlight.compareAndSet(false, true)) return;
        try {
            Thread worker = new Thread(() -> {
                try {
                    Thread.sleep(firstDelayMs);
                    final long deadline = android.os.SystemClock.elapsedRealtime() + retryWindowMs;
                    String why;
                    while (true) {
                        why = tryMoveSurveillanceToExternal(reason);
                        if (why == null) return;
                        if (android.os.SystemClock.elapsedRealtime() >= deadline) break;
                        Thread.sleep(RECORDING_MIGRATION_RETRY_INTERVAL_MS);
                    }
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (!why.isEmpty() && (survMoveLoggedAtMs == 0
                            || now - survMoveLoggedAtMs >= 10 * 60_000L)) {
                        survMoveLoggedAtMs = now;
                        logInfo("Surveillance move (" + reason + "): continuous recording stays on"
                                + " internal for now — " + why);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (Throwable t) {
                    logWarn("Surveillance move (" + reason + ") failed: " + t.getMessage());
                } finally {
                    surveillanceMoveInFlight.set(false);
                }
            }, "SurvStorageMove");
            worker.setDaemon(true);
            worker.start();
        } catch (Throwable t) {
            surveillanceMoveInFlight.set(false);
        }
    }

    /**
     * One move attempt. Null: stop (moved, or nothing to move). Otherwise retry; a non-empty
     * value says why the configured volume isn't usable yet.
     */
    private String tryMoveSurveillanceToExternal(String reason) throws InterruptedException {
        final StorageType type = surveillanceStorageType;
        final boolean sd = type == StorageType.SD_CARD;
        if (!sd && type != StorageType.USB) return null;
        com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
        com.overdrive.app.surveillance.SurveillanceEngineGpu sentry =
                (pipeline != null) ? pipeline.getSentry() : null;
        if (sentry == null || !sentry.isActive()) return "";
        if (!sentry.isContinuousMode()) return null;  // event clips resolve their folder per event
        if (!sentry.isRecording()) return "";
        File internal = internalSurveillanceDir;
        String activePath = activeEncoderOutputPath(pipeline);
        if (internal == null || activePath == null) return "";
        if (!internal.getAbsolutePath().equals(new File(activePath).getParent())) return null;
        if (isWriteFaulted(type)) return null;  // its passing re-test kicks a new check
        File target = sd ? sdCardSurveillanceDir : usbSurveillanceDir;
        String volume = sd ? sdCardPath : usbPath;
        if (!(sd ? sdCardAvailable : usbAvailable) || target == null || volume == null) {
            return type + " is not available";
        }
        long settledAt;
        synchronized (writeFaultLock) {
            settledAt = Math.max(sd ? sdOnlineAtMs : usbOnlineAtMs, writeFaultClearedAtMs[sd ? 0 : 1]);
        }
        long nowMs = android.os.SystemClock.elapsedRealtime();
        long usableForMs = nowMs - settledAt;
        if (usableForMs < SURV_MOVE_STABLE_MS) {
            return type + " has been usable for only " + (usableForMs / 1000) + " s";
        }
        long failedAt = survMoveFailedAtMs;
        if (failedAt > settledAt && nowMs - failedAt < SURV_MOVE_FAIL_COOLDOWN_MS
                && target.getAbsolutePath().equals(survMoveFailedTarget)) {
            return "a move to " + target.getAbsolutePath() + " failed " + ((nowMs - failedAt) / 1000)
                    + " s ago";
        }
        // Same "healthy" line as the physical-free reaper, so a moved session can't fill the card.
        long free = sd ? getSdCardFreeSpace() : getUsbFreeSpace();
        long floor = physicalFreeEmergencyFloorBytes(liveVolumeTotalBytes(type));
        if (free < floor) {
            return type + " has " + formatSize(free) + " free (needs " + formatSize(floor) + ")";
        }
        if (!isPathLikelyMounted(volume) || !pipeline.isStorageWriteReady(target)) {
            return target.getAbsolutePath() + " failed the write probe";
        }
        // The probes can take seconds: the setting or the card may have changed meanwhile.
        File currentTarget = sd ? sdCardSurveillanceDir : usbSurveillanceDir;
        if (surveillanceStorageType != type || isWriteFaulted(type) || currentTarget == null
                || !currentTarget.getAbsolutePath().equals(target.getAbsolutePath())) {
            return "";
        }
        final long armedAtMs = android.os.SystemClock.elapsedRealtime();  // a remount after this lifts a cooldown
        com.overdrive.app.surveillance.HardwareEventRecorderGpu.SegmentMove move =
                sentry.moveContinuousSegments(internal, target);
        if (move == null) return "the segment move could not be armed";
        // An armed rotation swaps within ~10 s (splice deadline), so these waits only expire when
        // the writer is stuck. Withdrawing then can still leave that rotation to run on internal,
        // so every unresolved case backs off like a failure instead of retrying.
        final int moved = com.overdrive.app.surveillance.HardwareEventRecorderGpu.SegmentMove.MOVED;
        final int notTaken = com.overdrive.app.surveillance.HardwareEventRecorderGpu.SegmentMove.NOT_TAKEN;
        final int failed = com.overdrive.app.surveillance.HardwareEventRecorderGpu.SegmentMove.FAILED;
        int outcome;
        try {
            if (!move.await(SURV_MOVE_CONFIRM_MS) && move.cancel()) {
                outcome = -1;
            } else {
                outcome = move.await(SURV_MOVE_CONFIRM_MS) ? move.outcome() : -1;
            }
        } catch (InterruptedException ie) {
            move.cancel();  // never leave a request for a later rotation to take unchecked
            throw ie;
        }
        if (outcome == moved) {
            logInfo("Surveillance move (" + reason + "): continuous recording was on internal ("
                    + activePath + ") — next segments go to " + target.getAbsolutePath());
            return null;
        }
        if (outcome == notTaken) return "";  // the recording ended or restarted meanwhile
        survMoveFailedTarget = target.getAbsolutePath();
        survMoveFailedAtMs = armedAtMs;
        if (outcome == failed) {
            boolean latched = reportWriteFault(target);
            logWarn("Surveillance move (" + reason + "): the next segment could not be opened in "
                    + target.getAbsolutePath() + " — continuous recording stays on internal"
                    + (latched ? " (card latched as refusing writes)"
                               : "; next try in 30 min or after the card remounts"));
        } else {
            long waitedS = (android.os.SystemClock.elapsedRealtime() - armedAtMs) / 1000;
            logWarn("Surveillance move (" + reason + "): the recorder did not start the next segment"
                    + " within " + waitedS + " s — next try in 30 min or after the card remounts");
        }
        return null;
    }

    private static final long SURV_MOVE_CONFIRM_MS = 5 * 60_000L;

    /** The shared recorder's open output file, or null. */
    private static String activeEncoderOutputPath(
            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline) {
        try {
            com.overdrive.app.surveillance.GpuMosaicRecorder rec = pipeline.getRecorder();
            com.overdrive.app.surveillance.HardwareEventRecorderGpu enc =
                    (rec != null) ? rec.getEncoder() : null;
            return (enc != null) ? enc.getCurrentOutputPath() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** True while a continuous sentry session writes to internal although surveillance is set to SD/USB. */
    private boolean isContinuousSurveillanceOnInternal() {
        if (surveillanceStorageType == StorageType.INTERNAL) return false;
        File internal = internalSurveillanceDir;
        if (internal == null) return false;
        try {
            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                    com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
            com.overdrive.app.surveillance.SurveillanceEngineGpu sentry =
                    (pipeline != null) ? pipeline.getSentry() : null;
            if (sentry == null || !sentry.isActive() || !sentry.isContinuousMode()
                    || !sentry.isRecording()) {
                return false;
            }
            String path = activeEncoderOutputPath(pipeline);
            return path != null && internal.getAbsolutePath().equals(new File(path).getParent());
        } catch (Throwable t) {
            return false;
        }
    }

    // SD volume vold marked unmountable (no filesystem UUID), for the watchdog's message.
    private volatile String sdUnreadableVolumeId;
    private final UnreadableSdRetry unreadableSdRetry = new UnreadableSdRetry();
    // Set under mountLock while a retry runs; on-demand SD callers don't queue behind it.
    private volatile boolean unreadableSdRetryRunning;
    private static final long FRAMEWORK_VOLUME_QUERY_TIMEOUT_MS = 2_000L;
    private final AtomicBoolean frameworkVolumeQueryInFlight = new AtomicBoolean(false);

    static final int LOCK_ACQUIRED = 1;
    static final int LOCK_TIMED_OUT = 0;
    static final int LOCK_SKIPPED_FOR_RETRY = -1;

    /**
     * tryLock in {@code sliceMs} slices up to {@code timeoutMs}, giving up as
     * soon as {@code retryRunning} reports a background retry (the lock holder
     * sets it once its retry starts).
     */
    static int lockUnlessSdRetryStarts(java.util.concurrent.locks.ReentrantLock lock,
            java.util.function.BooleanSupplier retryRunning, long timeoutMs, long sliceMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            if (retryRunning.getAsBoolean()) return LOCK_SKIPPED_FOR_RETRY;
            long leftNs = deadline - System.nanoTime();
            if (leftNs <= 0) return LOCK_TIMED_OUT;
            if (lock.tryLock(Math.min(leftNs, TimeUnit.MILLISECONDS.toNanos(sliceMs)), TimeUnit.NANOSECONDS)) {
                return LOCK_ACQUIRED;
            }
        }
    }

    /** `sm` exits 1 when it refused the command itself (no such volume, policy): vold wasn't asked. */
    static boolean smRefusedMount(int exitCode) {
        return exitCode == 1;
    }

    /** Back-off for asking vold to read an SD card it marked unmountable (elapsedRealtime ms). */
    static final class UnreadableSdRetry {
        static final long NO_CANDIDATE_QUIET_MS = 60_000L;
        private int failures;
        private long notBeforeMs;
        private long quietUntilMs;
        private boolean tryNow;

        synchronized boolean mayTry(long nowMs) {
            return tryNow || (nowMs >= notBeforeMs && nowMs >= quietUntilMs);
        }

        /** The framework named no SD card among the UUID-less rows (or didn't answer). */
        synchronized void onNoCandidate(long nowMs) {
            quietUntilMs = nowMs + NO_CANDIDATE_QUIET_MS;
            tryNow = false;
        }

        /** A try starts; it consumes a {@link #requestNow()}. Returns the try's number. */
        synchronized int startTry() {
            tryNow = false;
            return failures + 1;
        }

        /** The try failed. Returns the wait before the next one. */
        synchronized long onFailure(long nowMs) {
            failures++;
            long delayMs = uuidlessSdRetryDelayMs(failures);
            notBeforeMs = nowMs + delayMs;
            return delayMs;
        }

        /** ACC ON: the next pass tries at once, whatever the back-off says. */
        synchronized void requestNow() {
            tryNow = true;
        }

        /** The card is mounted again, by any path. */
        synchronized void reset() {
            failures = 0;
            notBeforeMs = 0;
            quietUntilMs = 0;
            tryNow = false;
        }
    }

    /**
     * Framework class ("SD"/"USB") of each public volume id, or null when the
     * framework can't be asked. getVolumes() is an unbounded Binder call, so it
     * runs on its own thread and this waits at most
     * FRAMEWORK_VOLUME_QUERY_TIMEOUT_MS; while an earlier call is still stuck,
     * this returns null at once.
     */
    private java.util.Map<String, String> frameworkPublicVolumeClasses() {
        if (!frameworkVolumeQueryInFlight.compareAndSet(false, true)) return null;
        final java.util.concurrent.atomic.AtomicReference<java.util.Map<String, String>> result =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread worker;
        try {
            worker = new Thread(() -> {
                try {
                    result.set(readFrameworkPublicVolumeClasses());
                } catch (Throwable t) {
                    logDebug("framework volume query failed: " + t.getMessage());
                } finally {
                    frameworkVolumeQueryInFlight.set(false);
                }
            }, "FwVolumeQuery");
            worker.setDaemon(true);
            worker.start();
        } catch (Throwable spawnFailure) {
            frameworkVolumeQueryInFlight.set(false);
            return null;
        }
        try {
            worker.join(FRAMEWORK_VOLUME_QUERY_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        return result.get();
    }

    private java.util.Map<String, String> readFrameworkPublicVolumeClasses() throws Exception {
        android.content.Context ctx = com.overdrive.app.daemon.CameraDaemon.getAppContext();
        if (ctx == null) return null;
        try { com.overdrive.app.shell.HiddenApiBypass.INSTANCE.bypass(); }
        catch (Throwable ignored) {}
        Object smSvc = ctx.getSystemService(android.content.Context.STORAGE_SERVICE);
        if (smSvc == null) return null;
        java.util.List<?> volumes = (java.util.List<?>)
                smSvc.getClass().getMethod("getVolumes").invoke(smSvc);
        if (volumes == null) return null;
        java.util.Map<String, String> classes = new java.util.HashMap<>();
        for (Object vi : volumes) {
            if ((Integer) vi.getClass().getMethod("getType").invoke(vi) != 0) continue;  // TYPE_PUBLIC
            Object disk = vi.getClass().getMethod("getDisk").invoke(vi);
            if (disk == null) continue;
            classes.put(String.valueOf(vi.getClass().getMethod("getId").invoke(vi)),
                    frameworkVolumeClass((Boolean) disk.getClass().getMethod("isSd").invoke(disk),
                            (Boolean) disk.getClass().getMethod("isUsb").invoke(disk)));
        }
        return classes;
    }

    /**
     * UUID vold read for {@code volumeId} after `sm mount` of a row that had
     * none, or null when it still can't read the card. Each look waits 1 s
     * first: the framework learns vold's state from asynchronous callbacks,
     * and from Android 11 `sm mount` itself returns before vold acts.
     */
    private String awaitUuidAfterMount(String volumeId) {
        boolean sawChecking = false;
        for (int look = 0; look < 4; look++) {
            try {
                Thread.sleep(1_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            String[] row = null;
            boolean listingComplete = false;
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"sm", "list-volumes", "all"});
                ProcessLines listing = readProcessLinesBounded(
                        p, false, 4_000, "sm list-volumes (after mounting " + volumeId + ")");
                listingComplete = listing.complete && listing.exitCode == 0;
                row = smVolumeRow(listing.lines, volumeId);
            } catch (Exception e) {
                logDebug("sm list-volumes after mounting " + volumeId + " failed: " + e.getMessage());
            }
            if (row != null && "checking".equals(row[0])) sawChecking = true;
            // Android 10's `sm mount` returns after vold is done: a second
            // unmountable look is vold's answer, not a lagging callback.
            MountReadBack step = mountReadBack(row, listingComplete, sawChecking,
                    Build.VERSION.SDK_INT <= 29 && look >= 1);
            if (step == MountReadBack.MOUNTED) return row[1];
            if (step == MountReadBack.FAILED) return null;
        }
        return null;
    }

    private boolean ensureVolumeMountedLocked(String targetClass, boolean force,
                                              boolean retryUnreadableSd) {
        boolean isSd = "SD".equals(targetClass);
        String currentPath = isSd ? sdCardPath : usbPath;
        boolean currentAvailable = isSd ? sdCardAvailable : usbAvailable;

        // Quick check: if path is already accessible, no work needed.
        // Use the cheap StatFs+canWrite probe — the touch+rm shell exec
        // (isMountWritable) blocks up to 2s under FUSE binder contention
        // from concurrent dir-walks, falsely reporting unmounted and
        // forcing the slow `sm mount` path even though the volume is fine.
        // This was the root of the "trips storage selection silently fails"
        // bug: setTripsStorageType → ensureExternalAvailable → here, and
        // the 2s timeout returned false → setTripsStorageType returned false.
        if (!force && currentAvailable && currentPath != null) {
            if (isPathLikelyMounted(currentPath)) {
                logDebug(targetClass + " already mounted at: " + currentPath);
                return true;
            }
        }

        logDebug("Mounting " + targetClass + "...");

        // Pre-mount discovery via /proc/mounts. On some BYD ROMs the system
        // remounts the SD slot itself a few seconds after ACC OFF, but `sm
        // list-volumes` lags behind the kernel's actual mount table — so the
        // SD is live at /storage/<uuid> but `sm` either omits the row or
        // reports it as `unmounted`. Without this probe, ensureVolumeMounted
        // would proceed to `sm mount <id>` (which fails because the kernel
        // already owns the mount) and fall back to internal storage despite
        // the card being writable the whole time.
        //
        // discoverVolumes()'s /proc/mounts pass already does the right thing,
        // but the mount path didn't share that knowledge. Run a discovery
        // pass FIRST; if it commits the field for our class, we're done.
        // Call the ...Locked form directly — we already hold mountLock.
        try {
            discoverVolumesLocked();
            if (isSd && sdCardAvailable && sdCardPath != null
                    && isPathLikelyMounted(sdCardPath)) {
                logInfo(targetClass + " already mounted via /proc/mounts: " + sdCardPath);
                if (isSd) initSdCardDirectories(); else initUsbDirectories();
                updateActiveDirectories();
                // Re-clamp any persisted limit above this now-mounted card's capacity
                // down to its real ceiling, so the slider max and the enforced limit
                // reflect the actual capacity.
                reclampLimitsToMountedCeilings();
                return true;
            }
            if (!isSd && usbAvailable && usbPath != null
                    && isPathLikelyMounted(usbPath)) {
                logInfo(targetClass + " already mounted via /proc/mounts: " + usbPath);
                initUsbDirectories();
                updateActiveDirectories();
                reclampLimitsToMountedCeilings();
                return true;
            }
        } catch (Throwable t) {
            // Discovery is best-effort here — never let it block the
            // sm-driven mount path below.
            logDebug("Pre-mount discovery threw: " + t.getMessage());
        }

        // Raw sm output captured here so we can dump it on failure. Some BYD
        // ROMs at ACC OFF emit no `public:` row for the SD slot at all —
        // distinguishing that from the "row exists but in unmounted state"
        // case is critical for diagnosis. Without the dump, the daemon log
        // shows "SD card mount failed" with no clue WHICH failure mode.
        StringBuilder rawSmOutput = new StringBuilder();
        String uuidlessSdVolume = null;  // UUID-less SD row being retried (see below)
        try {
            // Bounded drain (4s covers a healthy list-volumes many times
            // over): a hung `sm` can no longer block this thread — which
            // holds mountLock — on a bare readLine(). See
            // readProcessLinesBounded.
            Process listProcess = Runtime.getRuntime().exec(new String[]{"sm", "list-volumes", "all"});
            ProcessLines smList = readProcessLinesBounded(
                listProcess, false, 4_000, "sm list-volumes (ensureVolumeMounted)");
            String volumeId = null;
            String volumeUuid = null;
            int volMajor = -1, volMinor = -1;
            int publicRowCount = 0;
            int matchedRowCount = 0;

            for (String line : smList.lines) {
                line = line.trim();
                rawSmOutput.append(line).append('\n');
                logDebug("sm list-volumes: " + line);
                String[] parts = line.split("\\s+");
                if (!isPublicVolumeId(parts[0])) continue;
                publicRowCount++;
                if (parts.length < 3) continue;

                int[] dev = parsePublicVolumeDevice(parts[0]);
                if (dev == null) continue;
                int major = dev[0];
                int minor = dev[1];
                String state = parts[1];
                String thisUuid = parts[2];
                String klass = classifyPublicVolume(major, minor, thisUuid);
                if (!targetClass.equals(klass)) continue;  // wrong volume class
                matchedRowCount++;

                if ("mounted".equals(state)) {
                    String mountPath = "/storage/" + thisUuid;
                    // Cheap check (no shell fork). See note at the
                    // already-accessible branch above for why touch+rm is
                    // unsafe under contention.
                    if (isPathLikelyMounted(mountPath)) {
                        if (isSd) {
                            sdCardPath = mountPath;
                            sdCardAvailable = true;
                            learnSdUuid(thisUuid);  // remember for next unmount window
                        } else {
                            usbPath = mountPath;
                            usbAvailable = true;
                        }
                        logInfo(targetClass + " already mounted at: " + mountPath);
                        if (isSd) initSdCardDirectories(); else initUsbDirectories();
                        updateActiveDirectories();
                        reclampLimitsToMountedCeilings();
                        return true;
                    }
                    logWarn(targetClass + " volume " + parts[0] + " reports mounted but path " +
                        mountPath + " not accessible — will force remount");
                }

                volumeId = parts[0];
                volumeUuid = thisUuid;
                volMajor = major;
                volMinor = minor;
                break;
            }

            // A card vold could not read (blkid found no filesystem, state
            // "unmountable") is listed with no UUID: the loop above skips it,
            // and without a UUID it would classify as USB anyway. Only the
            // framework's disk flags say it is the SD card. Background passes
            // ask vold to read it again, with back-off; on-demand SD calls
            // that arrive meanwhile don't wait for it (ensureVolumeMounted).
            // Runs only when nothing above matched.
            if (isSd && volumeId != null) {
                sdUnreadableVolumeId = null;
            } else if (isSd && retryUnreadableSd) {
                if (uuidlessMountableRows(smList.lines).isEmpty()) {
                    sdUnreadableVolumeId = null;
                } else if (unreadableSdRetry.mayTry(android.os.SystemClock.elapsedRealtime())) {
                    java.util.Map<String, String> fwClasses = frameworkPublicVolumeClasses();
                    String[] unreadable = pickUuidlessSdVolume(smList.lines, fwClasses);
                    if (fwClasses != null) {
                        sdUnreadableVolumeId = unreadable != null && "unmountable".equals(unreadable[1])
                                ? unreadable[0] : null;
                    }
                    if (unreadable == null) {
                        unreadableSdRetry.onNoCandidate(android.os.SystemClock.elapsedRealtime());
                    } else if (isSdStillStuck(sdIoCounters(unreadable[0]))) {
                        // `sm mount` can't help; it only makes Android report the card unmountable again.
                        restartStuckReader();
                        unreadableSdRetry.startTry();
                        unreadableSdRetry.onFailure(android.os.SystemClock.elapsedRealtime());
                        logDebug("SD volume " + unreadable[0] + " is still stuck — not remounted");
                    } else {
                        int tryNumber = unreadableSdRetry.startTry();
                        unreadableSdRetryRunning = true;
                        logInfo("SD volume " + unreadable[0] + " is " + unreadable[1]
                            + " with no filesystem UUID — asking vold to read it again (try #"
                            + tryNumber + ")");
                        volumeId = unreadable[0];
                        uuidlessSdVolume = volumeId;  // volumeUuid stays null until vold reads one
                    }
                }
            }

            if (!smList.complete && volumeId == null) {
                // The listing was cut off before we saw a matching row —
                // don't log the "no match" diagnostic as if the enumeration
                // were authoritative.
                logWarn("sm list-volumes output incomplete (drain timeout) — "
                    + "treating this pass as inconclusive for " + targetClass);
            }

            // Diagnostic: capture the WHY of an `sm list-volumes` miss. On
            // affected BYD models at ACC OFF this often shows publicRows>0
            // but matchedRows==0 (slot present but classifier rejected it
            // because sys.byd.mSdcardUuid is empty during the transition).
            // The mismatch fingerprint tells us whether mitigation B (kernel
            // fallback) or mitigation C (path-based discovery) needs to fire.
            if (volumeId == null) {
                logInfo("sm list-volumes: no " + targetClass + " match (publicRows="
                    + publicRowCount + ", matchedRows=" + matchedRowCount
                    + ") — falling back to kernel-level retry");
                long nowMs = System.currentTimeMillis();
                if (rawSmOutput.length() > 0
                        && (nowMs - lastSmRawDumpAtMs) >= SM_RAW_DUMP_INTERVAL_MS) {
                    logInfo("sm list-volumes raw output:\n" + rawSmOutput.toString().trim());
                    lastSmRawDumpAtMs = nowMs;
                }
            }

            if (volumeId != null) {
                // 8s ceiling for the actual mount. Healthy SD/USB mounts on
                // BYD finish in <1s; anything past 8s is a stuck vold and
                // we'd rather fall back to internal than wedge the daemon.
                // The drain deadline covers the whole command (sm mount only
                // emits output at completion) — previously the readLine()
                // loops ran UNBOUNDED before waitForBounded, so a vold that
                // hung without closing its pipe blocked here forever while
                // holding mountLock.
                long[] ioBefore = uuidlessSdVolume != null ? sdIoCounters(volumeId) : null;
                Process mountProcess = Runtime.getRuntime().exec(new String[]{"sm", "mount", volumeId});
                ProcessLines mountOut = readProcessLinesBounded(
                    mountProcess, true, 8_000, "sm mount " + volumeId);
                StringBuilder output = new StringBuilder();
                for (String outLine : mountOut.lines) output.append(outLine).append("\n");

                int exitCode = mountOut.exitCode;
                logInfo("sm mount " + volumeId + " exit code: " + exitCode +
                    (output.length() > 0 ? ", output: " + output.toString().trim() : ""));

                if (uuidlessSdVolume != null) {
                    // `sm mount` exits 0 even when vold fails: read back what vold found.
                    volumeUuid = smRefusedMount(exitCode) ? null : awaitUuidAfterMount(volumeId);
                    if (volumeUuid != null) {
                        logInfo("SD volume " + volumeId + ": vold read filesystem UUID " + volumeUuid);
                    } else {
                        checkSdStuck(volumeId, ioBefore);
                    }
                }

                if (volumeUuid != null && (exitCode == 0 || uuidlessSdVolume != null)) {
                    String mountPath = "/storage/" + volumeUuid;
                    // A clean remount supersedes any open probe circuit for
                    // this path (the wedge that opened it was the pre-mount
                    // state) — otherwise the poll below would short-circuit
                    // false for up to 60s and report the fresh mount failed.
                    pathProbeWedgedUntilMs.remove(mountPath);
                    // Lengthened from 10 to 20 iterations (5s → 10s budget).
                    // On affected BYD models the FUSE bridge is published
                    // ~3-6s after `sm mount` returns 0 — the prior 5s budget
                    // raced the publication and falsely concluded the mount
                    // failed. Per-iteration cost is microseconds (StatFs +
                    // canWrite, no shell fork), so the longer poll is free
                    // when the mount is healthy.
                    boolean interrupted = false;
                    for (int i = 0; i < 20 && !interrupted; i++) {
                        try {
                            Thread.sleep(500);
                        } catch (InterruptedException ie) {
                            // Restore the flag and break — the watchdog (or
                            // shutdown path) is asking us to stop. Without
                            // this, the prior code swallowed the interrupt
                            // via the outer Exception catch and silently
                            // turned a shutdown request into 10s of polling.
                            Thread.currentThread().interrupt();
                            interrupted = true;
                            break;
                        }
                        if (isPathLikelyMounted(mountPath)) {
                            if (isSd) {
                                sdCardPath = mountPath;
                                sdCardAvailable = true;
                                learnSdUuid(volumeUuid);
                            } else {
                                usbPath = mountPath;
                                usbAvailable = true;
                            }
                            logInfo(targetClass + " mounted successfully at: " + mountPath
                                + " (poll attempt " + (i + 1) + "/20)");
                            if (isSd) initSdCardDirectories(); else initUsbDirectories();
                            updateActiveDirectories();
                            // Re-clamp a persisted oversized limit down to the now-
                            // mounted card's real ceiling (see the /proc/mounts branch).
                            reclampLimitsToMountedCeilings();
                            return true;
                        }
                        logDebug("Waiting for " + targetClass + " mount... attempt " + (i+1) + "/20");
                    }
                    logWarn(targetClass + " mount path not accessible after mount: " + mountPath);
                } else if (uuidlessSdVolume == null) {  // that path reports below
                    logWarn("sm mount " + volumeId + " failed with exit code: " + exitCode);
                }
            } else {
                logDebug("No public " + targetClass + " volume found in sm output");
            }

        } catch (Exception e) {
            logError("Error mounting " + targetClass + ": " + e.getMessage());
        }
        if (uuidlessSdVolume != null) {  // the retry above did not mount it
            long delayMs = unreadableSdRetry.onFailure(android.os.SystemClock.elapsedRealtime());
            if (!isSdStillStuck(sdIoCounters(uuidlessSdVolume))) {
                logWarn("SD volume " + uuidlessSdVolume + " still can't be mounted — next try in "
                    + (delayMs / 1000) + "s");
            }
        }

        // TODO: USB has no analogous kernel-level fallback. /sys/class/mmc_host
        // is mmc-only, so an equivalent USB probe would walk /sys/bus/usb/devices.
        // The reported symptom (ACC OFF → external storage invisible) is SD-only
        // so far; revisit if USB-only configs report the same pattern.
        // Kernel-level fallback for the "sm doesn't see the slot at all" case.
        // On affected BYD ROMs, ACC OFF transiently deregisters the volume from
        // vold's VolumeRecord — but the underlying mmcblk* device is still
        // alive and the kernel mount table either still holds it or is about
        // to. Two recovery routes:
        //   (a) The card may already be mounted by the system at /mnt/media_rw/
        //       or /storage/<uuid> with no `sm` row — discoverVolumes() picks
        //       this up via /proc/mounts. Run a fresh discovery and re-check.
        //   (b) The card is physically present (visible under /sys/class/mmc_host)
        //       but vold hasn't surfaced it yet — wait + re-discover up to 5
        //       times (5s total) for vold to catch up. We don't try `sm forget`
        //       or partition rescans here; those are too invasive and can leave
        //       a wedged volume worse off.
        // If neither route catches the card, fall through to internal storage —
        // the caller's existing fallback path handles that gracefully.
        if (isSd && !sdCardAvailable && isSdCardPhysicallyPresent()) {
            logInfo("Kernel fallback: SD slot reports a card present but sm/proc-mounts didn't find it — polling for vold catch-up");
            for (int i = 0; i < 5; i++) {
                try { Thread.sleep(1000); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                discoverVolumesLocked();  // already hold mountLock
                if (sdCardAvailable && sdCardPath != null
                        && isPathLikelyMounted(sdCardPath)) {
                    logInfo("Kernel fallback: SD picked up after " + (i + 1) + "s at " + sdCardPath);
                    initSdCardDirectories();
                    updateActiveDirectories();
                    // Re-clamp a persisted oversized limit down to the now-mounted
                    // card's real ceiling (see the /proc/mounts branch).
                    reclampLimitsToMountedCeilings();
                    return true;
                }
            }
            logWarn("Kernel fallback: SD slot card present but vold never surfaced it within 5s");
        }

        // Re-run discovery in case mount succeeded but we missed it
        discoverVolumesLocked();  // already hold mountLock
        return isSd ? sdCardAvailable : usbAvailable;
    }

    // sysfs card entry; the MMC/eMMC split is still made from each candidate's type file.
    private static final java.util.regex.Pattern MMC_CARD_ENTRY =
            java.util.regex.Pattern.compile("mmc\\d+:[0-9a-fA-F]+");

    /**
     * Probe whether the SD slot has a physical card inserted, independent of
     * vold/sm state. Used by the kernel-level mount fallback to distinguish
     * "card pulled" (give up cleanly) from "vold hasn't caught up yet" (worth
     * waiting on).
     *
     * <p><b>Bus-agnostic by design.</b> The SD reader on some BYD trims is
     * wired through a SCSI/USB-storage bridge, so the card enumerates under
     * block major 8 / {@code DEVNAME=sd*} and NEVER appears in
     * {@code /sys/class/mmc_host}. The historical mmc_host-only probe returned
     * false on those vehicles, so this fallback never armed: an ACC-OFF
     * vold-drop then fell back to internal storage for the whole (~tens of
     * seconds) republish window even though the card was physically seated the
     * entire time (see the SCSI-bridge ACC-OFF unmount report, 2026-06).
     *
     * <p>Two SD-specific signals, in order. Neither false-positives on the
     * always-present internal eMMC or on a real USB stick — both of which a
     * raw block-device / major-8 scan would wrongly match, which is exactly
     * why we do NOT scan {@code /sys/block} or {@code /sys/class/scsi_disk}
     * here:
     * <ol>
     *   <li><b>{@code sys.byd.isSDExist}</b> — BYD vendor prop. EXPECTED to
     *       report SD-slot occupancy bus-agnostically (independent of how the
     *       kernel surfaces the device), which is what would cover the
     *       SCSI-bridged case. {@code ExternalStorageCleaner} already reads
     *       this prop. <b>Unverified on-car for major-8/sd* bridged readers as
     *       of 2026-06</b> — the raw value is logged on every probe (see below)
     *       so a single ACC-OFF device session (card seated, then pulled)
     *       resolves both (a) whether it is populated for the bridged reader
     *       and (b) whether it tracks live occupancy or can latch stale. NOTE
     *       we intentionally do NOT corroborate with {@code sys.byd.mSdcardUuid}
     *       (as ExternalStorageCleaner does) here: that prop is empty during
     *       the very unmount window this probe recovers from, so requiring it
     *       would defeat the fallback.</li>
     *   <li><b>{@code /sys/class/mmc_host/mmcN/mmcN:*}</b> — the original
     *       MMC-bus probe, retained for non-BYD hosts and for the case where
     *       the prop is unavailable. The kernel publishes this entry as soon
     *       as a card is electrically detected on the native MMC subsystem.</li>
     * </ol>
     *
     * <p>This probe is consulted only inside the SD kernel-fallback branch,
     * which is reached only after {@code sm}/{@code /proc/mounts} already failed
     * to find the SD — i.e. not on any hot path during normal operation — so
     * logging the raw prop value on each call is a ~per-watchdog-tick cadence
     * during an outage, not a flood.
     *
     * @return true if a card is physically present in the SD slot
     */
    /**
     * Whether the SD watchdog should try a remount this tick (#842). A card that is still present
     * is always retried; one that has left the bus is retried for the first few ticks, then only
     * every {@link #SD_WATCHDOG_QUIET_LOG_INTERVAL} ticks (~5 min at the 15 s tick).
     */
    static boolean shouldAttemptSdRemount(int consecutiveFailures, boolean physicallyPresent) {
        if (physicallyPresent) return true;
        if (consecutiveFailures <= SD_REMOUNT_EAGER_ATTEMPTS) return true;
        return consecutiveFailures % SD_WATCHDOG_QUIET_LOG_INTERVAL == 0;
    }

    /** Remount attempts made at the normal tick before an absent card is retried only rarely. */
    static final int SD_REMOUNT_EAGER_ATTEMPTS = 4;

    private boolean isSdCardPhysicallyPresent() {
        // Signal 1 (vendor prop, EXPECTED bus-agnostic + SD-specific): the BYD
        // firmware's own SD-slot occupancy flag. Intended to cover SCSI/USB-
        // bridged SD readers (major 8 / sd*) that never surface under
        // /sys/class/mmc_host. Log the RAW value so on-car behavior (populated?
        // live vs sticky?) is resolvable from the daemon log in one session.
        try {
            String sdExist = getSystemProperty("sys.byd.isSDExist");
            logInfo("isSdCardPhysicallyPresent: sys.byd.isSDExist='" + sdExist + "'");
            if ("true".equalsIgnoreCase(sdExist)) {
                return true;
            }
        } catch (Throwable t) {
            logDebug("isSdCardPhysicallyPresent: sys.byd.isSDExist read failed: " + t.getMessage());
        }

        // Signal 2 (MMC bus): /sys/class/mmc_host/mmcN/mmcN:* card-present entry.
        // MUST be SD-specific: internal eMMC ALSO creates a child here (typically
        // mmc0:0001), so a blanket "any mmcN:HEX child" match false-positives on
        // the always-present eMMC. That false positive is dangerous now that the
        // single-volume tiebreaker (discoverVolumes Method 4) consults this probe
        // to PROMOTE a lone volume to SD — on a real-USB-only box it would wrongly
        // promote the USB stick to SD and persist it via learnSdUuid(). So we
        // read each card's `type` attribute and accept ONLY type "SD"/"SDIO"
        // (eMMC reports "MMC"). If `type` can't be read we conservatively do NOT
        // match — better to miss the kernel-fallback recovery (Signal 1
        // sys.byd.isSDExist covers the BYD fleet anyway) than to misclassify.
        try {
            File mmcHostDir = new File("/sys/class/mmc_host");
            if (RemovableStorageFs.exists(mmcHostDir) && RemovableStorageFs.isDirectory(mmcHostDir)) {
                File[] hosts = RemovableStorageFs.listFiles(mmcHostDir);
                if (hosts != null) {
                    for (File host : hosts) {
                        File[] children = RemovableStorageFs.listFiles(host);
                        if (children == null) continue;
                        for (File child : children) {
                            if (!MMC_CARD_ENTRY.matcher(child.getName()).matches()) continue;
                            // Discriminate external SD from internal eMMC via the
                            // card `type` sysfs node: "SD"/"SDIO" = removable card,
                            // "MMC" = soldered eMMC.
                            File typeFile = new File(child, "type");
                            if (!RemovableStorageFs.isFile(typeFile) || !RemovableStorageFs.canRead(typeFile)) continue;
                            try (BufferedReader tr = new BufferedReader(new FileReader(typeFile))) {
                                String type = tr.readLine();
                                if (type != null) {
                                    type = type.trim().toUpperCase(java.util.Locale.US);
                                    if (type.startsWith("SD")) {
                                        logInfo("isSdCardPhysicallyPresent: mmc_host card type="
                                                + type + " at " + child.getName());
                                        return true;
                                    }
                                }
                            } catch (Exception ignored) {}
                        }
                    }
                }
            }
        } catch (Throwable t) {
            logDebug("isSdCardPhysicallyPresent probe failed: " + t.getMessage());
        }
        // Neither signal found a card. Log so the silent-give-up path is
        // visible in the daemon log (the kernel fallback will not arm).
        logInfo("isSdCardPhysicallyPresent: no card detected (isSDExist not true, no mmc_host card entry)");
        return false;
    }

    /**
     * Cheap probe: is any USB mass-storage device attached?
     *
     * <p>Used by the single-volume tiebreaker in {@link #discoverVolumes}
     * to distinguish "lone SCSI-bridged SD card" (no USB device → treat as
     * SD) from "real USB stick is the only thing inserted" (USB device
     * present → keep classifying as USB). We walk {@code /sys/bus/usb/devices}
     * for entries with {@code bInterfaceClass=08} (Mass Storage); pure-host
     * USB ports have no children matching that. Returns false on probe error
     * so the tiebreaker stays conservative — better to miss the SD promotion
     * than to misclassify a real USB stick as SD.
     */
    private boolean isUsbDeviceAttached() {
        try {
            File usbDir = new File("/sys/bus/usb/devices");
            if (!RemovableStorageFs.exists(usbDir) || !RemovableStorageFs.isDirectory(usbDir)) return false;
            File[] devices = RemovableStorageFs.listFiles(usbDir);
            if (devices == null) return false;
            for (File dev : devices) {
                // Skip root hubs (usb1, usb2, …) — those are always present
                // even when nothing is plugged in. Real attached devices show
                // up as e.g. 1-1, 1-1.2 (port path notation).
                String name = dev.getName();
                if (name.startsWith("usb") || !name.contains("-")) continue;
                File[] children = RemovableStorageFs.listFiles(dev);
                if (children == null) continue;
                for (File child : children) {
                    File classFile = new File(child, "bInterfaceClass");
                    if (!RemovableStorageFs.isFile(classFile) || !RemovableStorageFs.canRead(classFile)) continue;
                    try (BufferedReader r = new BufferedReader(new FileReader(classFile))) {
                        String cls = r.readLine();
                        // 08 = USB Mass Storage. 06 = Image (cameras), other
                        // classes (HID etc.) won't surface as a public:
                        // volume in sm list-volumes anyway.
                        if (cls != null && "08".equalsIgnoreCase(cls.trim())) return true;
                    } catch (Exception ignored) {}
                }
            }
        } catch (Throwable t) {
            logDebug("isUsbDeviceAttached probe failed: " + t.getMessage());
        }
        return false;
    }
    
    /**
     * Check if SD card is currently mounted (without attempting to mount).
     * Simply checks if the path exists and is writable.
     *
     * @return true if SD card is mounted
     */
    public boolean isSdCardMounted() {
        if (sdCardPath == null) {
            return false;
        }
        return isMountWritable(sdCardPath);
    }

    /**
     * Cheap liveness check for the SD card mount, suitable for the watchdog
     * tick (called every 15s). Avoids forking a `touch+rm` shell — that
     * probe blocks for up to 2s under FUSE binder contention from concurrent
     * dir-walks (recordings/stats, storage/external, etc.) and falsely
     * reports "unmounted", triggering a remount cascade that itself runs
     * more shell forks and amplifies the contention.
     *
     * <p>Layered check, fail-fast:
     * <ol>
     *   <li>Path resolved? Directory exists? — Java {@code File} API, no fork.</li>
     *   <li>{@code StatFs.getTotalBytes()} — single binder call, ~200µs.</li>
     *   <li>{@code File.canWrite()} — Java permission check, no fork.</li>
     * </ol>
     * Three signals all green = mount is live. The expensive write probe is
     * reserved for {@link #isMountWritable} which callers invoke when they
     * are about to actually write.
     */
    public boolean isSdCardLikelyMounted() {
        if (sdCardPath == null) return false;
        File d = new File(sdCardPath);
        if (!RemovableStorageFs.exists(d) || !RemovableStorageFs.isDirectory(d)) return false;
        try {
            if (RemovableStorageFs.statFsTotalBytes(sdCardPath) <= 0) return false;
        } catch (Throwable t) {
            return false;
        }
        return RemovableStorageFs.canWrite(d);
    }

    /**
     * Check if USB drive is currently mounted (without attempting to mount).
     */
    public boolean isUsbMounted() {
        if (usbPath == null) {
            return false;
        }
        return isMountWritable(usbPath);
    }

    private static final long MOUNT_WRITE_PROBE_TIMEOUT_MS = 3_000L;
    private final java.util.concurrent.ConcurrentHashMap<String, Thread> mountWriteProbeInFlight =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean backgroundRemountInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * {@link #isSdCardMounted()} / {@link #isUsbMounted()} on a probe thread bounded to
     * {@link #MOUNT_WRITE_PROBE_TIMEOUT_MS}. Null when the volume did not answer in time or an
     * earlier probe of it is still stuck in the kernel.
     */
    public Boolean isMountWritableBounded(StorageType type) {
        final String path = (type == StorageType.SD_CARD) ? sdCardPath
                : (type == StorageType.USB) ? usbPath : null;
        if (path == null) return Boolean.FALSE;
        Thread prior = mountWriteProbeInFlight.get(path);
        if (prior != null && prior.isAlive()) return null;
        final boolean[] writable = {false};
        Thread probe = new Thread(() -> {
            try {
                writable[0] = isMountWritable(path);
            } catch (Throwable ignored) {
                // writable stays false
            } finally {
                mountWriteProbeInFlight.remove(path, Thread.currentThread());
            }
        }, "MountWriteProbe");
        probe.setDaemon(true);
        mountWriteProbeInFlight.put(path, probe);
        try {
            probe.start();
        } catch (Throwable t) {
            mountWriteProbeInFlight.remove(path, probe);
            return null;
        }
        try {
            probe.join(MOUNT_WRITE_PROBE_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        if (probe.isAlive()) return null;
        return writable[0];
    }

    /** {@code ensure*Mounted(true)} on a background thread; a request while one is running is dropped. */
    public void remountInBackground(StorageType type) {
        if (type != StorageType.SD_CARD && type != StorageType.USB) return;
        if (!backgroundRemountInFlight.compareAndSet(false, true)) return;
        final String label = (type == StorageType.SD_CARD) ? "SD card" : "USB";
        Thread remount = new Thread(() -> {
            try {
                boolean mounted = (type == StorageType.SD_CARD)
                        ? ensureSdCardMounted(true, true) : ensureUsbMounted(true);
                if (!mounted) logWarn(label + " background remount failed");
            } catch (Throwable t) {
                logWarn(label + " background remount failed: " + t.getMessage());
            } finally {
                backgroundRemountInFlight.set(false);
            }
        }, "BackgroundRemount");
        remount.setDaemon(true);
        try {
            remount.start();
        } catch (Throwable t) {
            backgroundRemountInFlight.set(false);
        }
    }

    /**
     * Cheap, fork-free USB-mount probe — mirrors {@link #isSdCardLikelyMounted}
     * for the USB volume. Used by the per-minute watchdog tick so we don't
     * spawn a shell ({@code touch} via {@link #isMountWritable}) every cycle.
     *
     * <p>FIX (audit R5): a {@code touch+rm} fork on every tick (1/min) under
     * FUSE binder contention can itself amplify the contention that the
     * watchdog is supposed to recover from, plus the false-positive "USB
     * unmounted" reading after every UI settings save (when the page reflexively
     * walks USB via /api/storage/external + /api/recordings/stats). The cheap
     * StatFs+canWrite path has none of those side effects.
     *
     * <p>The expensive write-probe is reserved for {@link #isMountWritable} —
     * callers that are about to actually write call it before mid-segment
     * fsync points, where a 2s probe stall is preferable to a silently-vanished
     * mount.
     */
    public boolean isUsbLikelyMounted() {
        if (usbPath == null) return false;
        File d = new File(usbPath);
        if (!RemovableStorageFs.exists(d) || !RemovableStorageFs.isDirectory(d)) return false;
        try {
            if (RemovableStorageFs.statFsTotalBytes(usbPath) <= 0) return false;
        } catch (Throwable t) {
            return false;
        }
        return RemovableStorageFs.canWrite(d);
    }

    /**
     * Classify which physical volume a recording's absolute path lives on,
     * purely from the path string. This is the single source of truth for the
     * per-clip storage badge shown in the recordings library (events.html) and
     * the native recording fragments: because the SD card on this BYD fleet is
     * bridged behind the USB power rail, cutting USB power unmounts the SD and
     * recordings transparently fall back to internal storage (see
     * {@link #resolveActive}). That fallback is otherwise invisible — a clip the
     * user expected on the SD card silently lands on internal. Tagging each clip
     * with where it ACTUALLY landed makes the fallback visible at the level that
     * matters (the individual file), without any new persisted state.
     *
     * <p>Path-based, not mount-based, on purpose: a historical clip must still
     * classify correctly long after the volume it was written to was removed.
     * We match the path prefix against the internal base dir and the currently
     * resolved SD/USB mount roots. Anything under the internal base — including
     * the legacy app-files dir — is INTERNAL. A path under the live SD/USB root
     * is SD_CARD/USB respectively. When the path is under neither (e.g. a clip
     * written to an SD card that has since been swapped for one mounted at a
     * different uuid path), we fall back to: not-internal + a /storage/ prefix
     * that is neither the live USB root ⇒ SD_CARD (the common case), else null
     * ("unknown") so the UI can omit the badge rather than mislabel.
     *
     * @param absPath absolute path of the recording file (or its directory)
     * @return "INTERNAL", "SD_CARD", "USB", or {@code null} if unclassifiable
     */
    public String classifyStorageForPath(String absPath) {
        if (absPath == null || absPath.isEmpty()) return null;
        // Internal base (and the legacy app-files dir) → INTERNAL.
        if (absPath.startsWith(INTERNAL_BASE_DIR)
                || absPath.startsWith(LEGACY_APP_FILES_DIR)) {
            return StorageType.INTERNAL.name();
        }
        // Live mount roots take precedence — exact-volume match.
        final String sd = sdCardPath;
        final String usb = usbPath;
        if (sd != null && !sd.isEmpty() && absPath.startsWith(sd)) {
            return StorageType.SD_CARD.name();
        }
        if (usb != null && !usb.isEmpty() && absPath.startsWith(usb)) {
            return StorageType.USB.name();
        }
        // Path is external (under /storage/<uuid>/...) but doesn't match a
        // currently-resolved root — most likely an SD card written in a prior
        // session/swap. /storage/emulated is always the internal emulated
        // volume on this platform; treat that as INTERNAL, every other
        // /storage/ subtree as SD_CARD (the dominant external on BYD head
        // units; a USB stick that's since been unplugged is rare and the
        // badge degrades gracefully to "SD_CARD" rather than mislabeling).
        if (absPath.startsWith("/storage/emulated")) {
            return StorageType.INTERNAL.name();
        }
        if (absPath.startsWith("/storage/") || absPath.startsWith("/mnt/")) {
            return StorageType.SD_CARD.name();
        }
        return null;
    }

    /**
     * Ensure storage is ready for use.
     * If SD/USB storage is selected but not mounted, attempts to mount it.
     * If mount fails, falls back to internal storage.
     *
     * @param forSurveillance true if checking for surveillance, false for recordings
     * @return true if storage is ready (either SD/USB mounted or fallback to internal)
     */
    public boolean ensureStorageReady(boolean forSurveillance) {
        StorageType selectedType = forSurveillance ? surveillanceStorageType : recordingsStorageType;

        if (selectedType == StorageType.INTERNAL) {
            // Internal storage is always ready
            return true;
        }

        // CRITICAL: Don't switch storage location while recording is active
        // This prevents files from being split across volumes
        if (!forSurveillance && recordingActive.get()) {
            logDebug("Recording active - not switching storage location");
            return true;
        }
        if (forSurveillance && surveillanceActive.get()) {
            logDebug("Surveillance active - not switching storage location");
            return true;
        }

        if (selectedType == StorageType.SD_CARD) {
            if (!isSdCardMounted()) {
                logInfo("SD card not mounted, attempting to mount for " +
                    (forSurveillance ? "surveillance" : "recordings"));
                if (!ensureSdCardMounted()) {
                    logWarn("Failed to mount SD card, falling back to internal storage");
                    // Let updateActiveDirectories handle the fallback via
                    // resolveActive — single source of truth for "configured
                    // external missing → use internal." Avoids the partial
                    // assignment trap (writing only surveillanceDir+proximityDir
                    // while leaving recordingsDir/tripsDir at stale values).
                    updateActiveDirectories();
                    return true;
                }
                // Index notification for this freshly-mounted volume happens
                // centrally in the ensureVolumeMounted wrapper (which
                // ensureSdCardMounted just delegated to) — it detects the
                // unavailable→mounted transition for EVERY mount path, not
                // just this one. See notifyIfVolumeCameOnline.
                initSdCardDirectories();
                updateActiveDirectories();
                // Pre-reserve space on SD card by cleaning BYD dashcam files if needed
                try {
                    ExternalStorageCleaner cleaner = ExternalStorageCleaner.getInstance();
                    if (cleaner.isEnabled() && cleaner.isSdCardAvailable()) {
                        cleaner.ensureReservedSpace();
                    }
                } catch (Exception e) {
                    logWarn("Pre-recording CDR cleanup failed: " + e.getMessage());
                }
                return true;
            }
            initSdCardDirectories();
            updateActiveDirectories();

            // Pre-reserve space on SD card by cleaning BYD dashcam files if needed
            try {
                ExternalStorageCleaner cleaner = ExternalStorageCleaner.getInstance();
                if (cleaner.isEnabled() && cleaner.isSdCardAvailable()) {
                    cleaner.ensureReservedSpace();
                }
            } catch (Exception e) {
                logWarn("Pre-recording CDR cleanup failed: " + e.getMessage());
            }
            return true;
        }

        if (selectedType == StorageType.USB) {
            if (!isUsbMounted()) {
                logInfo("USB not mounted, attempting to mount for " +
                    (forSurveillance ? "surveillance" : "recordings"));
                if (!ensureUsbMounted()) {
                    logWarn("Failed to mount USB, falling back to internal storage");
                    updateActiveDirectories();
                    return true;
                }
                // Symmetric to the SD branch above — index notification is
                // centralized in the ensureVolumeMounted wrapper.
                initUsbDirectories();
                updateActiveDirectories();
                return true;
            }
            initUsbDirectories();
            updateActiveDirectories();
            return true;
        }

        return true;
    }

    /**
     * Boot/ACC-on mount-race guard: give the configured external volume a
     * short, bounded window to finish mounting before a caller snapshots its
     * output directory.
     *
     * <p>The constructor mounts SD/USB on the background "StorageMountInit"
     * thread so daemon boot isn't wedged by the post-update vold-unmount
     * stall. Consumers see INTERNAL until that mount lands, then transparently
     * switch — but a surveillance event firing inside that 2-15s window pins
     * its event dir to the internal fallback for the first 1-2 events. This
     * helper lets the enable path PAUSE briefly so the first event's dir is
     * the real external path.
     *
     * <p>It is a strict OBSERVER: it does NOT attempt a mount of its own (the
     * background thread and the concurrent {@link #ensureStorageReady} call
     * are already doing that). Forking another unsynchronized mount here would
     * double up on the FUSE contention the {@code isSdCardLikelyMounted}
     * rationale takes pains to avoid. It only watches the volatile
     * availability flag flip.
     *
     * <p>No-op fast-outs (return immediately, never wait):
     * <ul>
     *   <li>configured INTERNAL → true</li>
     *   <li>configured external already available → true</li>
     *   <li>configured SD but no card physically present → false</li>
     * </ul>
     * Reads the RAW configured type ({@link #surveillanceStorageType}) on
     * purpose: {@link #normalizeStorageType} coerces SD/USB to INTERNAL
     * exactly when the volume isn't available, which is the state we want to
     * WAIT on, not skip.
     *
     * @param timeoutMs maximum time to wait for the flag to flip
     * @return true if the configured volume is (or became) available, false if
     *         it's still unavailable after the wait — caller falls back to
     *         internal for now; the watchdog switches subsequent events later
     */
    public boolean waitForConfiguredExternalMount(long timeoutMs) {
        StorageType t = surveillanceStorageType;            // RAW configured type
        boolean isSd = (t == StorageType.SD_CARD);
        boolean isUsb = (t == StorageType.USB);
        if (!isSd && !isUsb) return true;                   // INTERNAL → no-op
        // Readiness = availability flag AND the surveillance dir field is published.
        // The mount writers (ensureVolumeMounted / discoverVolumes) flip
        // sdCardAvailable/usbAvailable BEFORE the lock-free initSdCardDirectories()
        // populates sdCardSurveillanceDir, so a reader can legitimately observe
        // available==true while the dir is still null. resolveActive() then falls
        // back to internal precisely in that window (`available && dir==null` →
        // internal), which is the first-event-on-internal residual this wait targets.
        // Requiring the dir field keeps the enable-time wait honest so the first
        // trigger only proceeds once the path it will resolve is actually published.
        if (isSd && sdCardAvailable && sdCardSurveillanceDir != null) return true;   // ready → no-op
        if (isUsb && usbAvailable && usbSurveillanceDir != null) return true;
        // Genuinely-absent fast-out: only bother polling when the volume could
        // plausibly land. SD has a cheap physical-present probe; USB has no
        // equivalent, so a USB-configured-but-absent stick polls the full
        // window before falling back (tolerable, once per arm).
        if (isSd && !isSdCardPhysicallyPresent()) {
            logInfo("waitForConfiguredExternalMount: SD configured but no card physically present — not waiting");
            return false;
        }
        long deadline = System.currentTimeMillis() + Math.max(0, timeoutMs);
        while (System.currentTimeMillis() < deadline) {
            if (isSd && sdCardAvailable && sdCardSurveillanceDir != null) return true;
            if (isUsb && usbAvailable && usbSurveillanceDir != null) return true;
            try {
                Thread.sleep(250);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return isSd ? (sdCardAvailable && sdCardSurveillanceDir != null)
                            : (usbAvailable && usbSurveillanceDir != null);
            }
        }
        boolean landed = isSd ? (sdCardAvailable && sdCardSurveillanceDir != null)
                              : (usbAvailable && usbSurveillanceDir != null);
        if (!landed) {
            logWarn("waitForConfiguredExternalMount: " + t + " not ready after " + timeoutMs +
                "ms (available+dir) — falling back to internal for now (watchdog will switch later)");
        }
        return landed;
    }

    // Some BYD vold builds (Shark 6) name public volumes "M:N" instead of AOSP's "public:M,N".
    private static final java.util.regex.Pattern BARE_PUBLIC_VOLUME_ID =
            java.util.regex.Pattern.compile("\\d+:\\d+");

    static boolean isPublicVolumeId(String volumeId) {
        return volumeId != null && (volumeId.startsWith("public:")
                || BARE_PUBLIC_VOLUME_ID.matcher(volumeId).matches());
    }

    /** {major, minor} of an {@link #isPublicVolumeId} id, or null when unparsable. */
    static int[] parsePublicVolumeDevice(String volumeId) {
        String[] dev = volumeId.startsWith("public:")
                ? volumeId.substring("public:".length()).split(",")
                : volumeId.split(":");
        try {
            return new int[]{Integer.parseInt(dev[0]), Integer.parseInt(dev[1])};
        } catch (Exception e) {
            return null;
        }
    }

    /** True when an `sm list-volumes` UUID token is a real filesystem UUID. */
    static boolean hasFsUuid(String token) {
        return token != null && !token.isEmpty() && !"null".equals(token);
    }

    /** {state, UUID token or ""} of {@code volumeId}'s `sm list-volumes` row, or null when absent. */
    static String[] smVolumeRow(List<String> smLines, String volumeId) {
        for (String line : smLines) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 2 || !parts[0].equals(volumeId)) continue;
            return new String[]{parts[1], parts.length >= 3 ? parts[2] : ""};
        }
        return null;
    }

    /**
     * {id, state} of each public row with no filesystem UUID (blkid found none,
     * so `sm` prints nothing or "null") in a state vold mounts from.
     */
    static List<String[]> uuidlessMountableRows(List<String> smLines) {
        List<String[]> rows = new ArrayList<>();
        for (String line : smLines) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 2 || !isPublicVolumeId(parts[0])) continue;
            if (parts.length >= 3 && hasFsUuid(parts[2])) continue;  // the UUID matcher's rows
            if ("unmountable".equals(parts[1]) || "unmounted".equals(parts[1])) {
                rows.add(new String[]{parts[0], parts[1]});
            }
        }
        return rows;
    }

    /** The uuid-less mountable row whose disk the framework flags as SD, or null. */
    static String[] pickUuidlessSdVolume(List<String> smLines,
                                         java.util.Map<String, String> frameworkClassById) {
        if (frameworkClassById == null || frameworkClassById.isEmpty()) return null;
        for (String[] row : uuidlessMountableRows(smLines)) {
            if ("SD".equals(frameworkClassById.get(row[0]))) return row;
        }
        return null;
    }

    enum MountReadBack { MOUNTED, FAILED, PENDING }

    /**
     * One look at a volume's `sm` row ({state, uuid}) after `sm mount`. The row
     * still reads "unmountable" until vold reports back, so that is final only
     * once vold was seen checking, or when {@code unmountableIsFinal}. A
     * complete listing without the row means the volume is gone.
     */
    static MountReadBack mountReadBack(String[] row, boolean listingComplete, boolean sawChecking,
                                       boolean unmountableIsFinal) {
        if (row == null) return listingComplete ? MountReadBack.FAILED : MountReadBack.PENDING;
        if (("mounted".equals(row[0]) || "checking".equals(row[0])) && hasFsUuid(row[1])) {
            return MountReadBack.MOUNTED;
        }
        if ("unmountable".equals(row[0]) && (sawChecking || unmountableIsFinal)) {
            return MountReadBack.FAILED;
        }
        return MountReadBack.PENDING;
    }

    /** "SD" or "USB" from the framework's disk flags; SD wins when a ROM sets both. */
    static String frameworkVolumeClass(boolean isSd, boolean isUsb) {
        if (isSd) return "SD";
        return isUsb ? "USB" : null;
    }

    static final long UUIDLESS_SD_RETRY_BASE_MS = 30_000L;
    static final long UUIDLESS_SD_RETRY_MAX_MS = 30 * 60_000L;

    /** Wait before asking vold to read an unreadable SD card again: 30 s, doubling to 30 min. */
    static long uuidlessSdRetryDelayMs(int failures) {
        if (failures <= 0) return 0L;
        long delay = UUIDLESS_SD_RETRY_BASE_MS;
        for (int i = 1; i < failures && delay < UUIDLESS_SD_RETRY_MAX_MS; i++) delay *= 2;
        return Math.min(delay, UUIDLESS_SD_RETRY_MAX_MS);
    }

    /** Watchdog line for a tick that doesn't remount a card the BYD prop reports absent. */
    static String sdAbsentWatchdogMessage(int attempt, String unreadableVolumeId) {
        if (unreadableVolumeId != null) {
            return "SD card watchdog: card " + unreadableVolumeId + " is in the reader but Android can't"
                + " read it (attempt #" + attempt + ") — restarting the head unit makes it re-read the card";
        }
        return "SD card watchdog: card is not on the bus (attempt #" + attempt + ") — remounting every"
            + " ~5 min until it reappears; restarting the head unit usually brings it back";
    }

    /**
     * Classify a public volume as SD or USB.
     *
     * Three signals, in order of authority:
     *   1. {@code sys.byd.mSdcardUuid} — vendor-set prop carrying the UUID of
     *      the SD card slot's volume. Present on BYD head-units; the most
     *      reliable signal because the firmware itself decides what the
     *      slot is. We compare against the volume's UUID (parts[2] from sm
     *      list-volumes), so this works even when the kernel exposes the
     *      SD reader through a USB/SCSI bridge (which surfaces the device
     *      under major 8 / DEVNAME=sd*, otherwise indistinguishable from
     *      a real USB stick — see Seal 2026-05 firmware).
     *   2. {@code /sys/dev/block/M:N/uevent} DEVNAME — kernel-level. Reliable
     *      when the SD goes through the standard mmc subsystem (major 179),
     *      misleading when SD is bridged through SCSI (sda*). Used as the
     *      first fallback when the BYD prop didn't match.
     *   3. Linux major-number table — last resort.
     *      - 179         → mmcblk* (SD slot)                → SD
     *      - 8, 65..71,  → sd* (SCSI; USB-OTG flash drives) → USB
     *        128..135
     *
     * @return "SD", "USB", or null if classification failed (treat as
     *         "don't claim it for either" — better than misclassifying).
     */
    private String classifyPublicVolume(int major, int minor, String volumeUuid) {
        // Signal 1 (vendor-authoritative, live-only): does this volume's UUID
        // match the BYD SD-slot UUID prop? Most reliable WHEN populated, but
        // BYD only writes the prop while the card is mounted, so this misses
        // during the unmount window between ACC OFF and our remount attempt.
        if (volumeUuid != null && !volumeUuid.isEmpty()) {
            String sdUuid = getSystemProperty("sys.byd.mSdcardUuid");
            if (sdUuid != null && !sdUuid.isEmpty() && sdUuid.equalsIgnoreCase(volumeUuid)) {
                return "SD";
            }
        }

        // Signal 1b (vendor-authoritative, persistent): UUID we previously
        // confirmed as SD via a successful mount. Survives the unmount
        // window where the BYD vendor prop returns empty. The FAT volume
        // serial in `volumeUuid` is stable across remount cycles for the
        // same physical card, so a match here is conclusive.
        if (volumeUuid != null && !volumeUuid.isEmpty()) {
            String learned = readLearnedSdUuid();
            if (!learned.isEmpty() && learned.equalsIgnoreCase(volumeUuid)) {
                return "SD";
            }
        }

        // Signal 2: DEVNAME from the kernel uevent.
        try {
            File ueventFile = new File("/sys/dev/block/" + major + ":" + minor + "/uevent");
            if (RemovableStorageFs.exists(ueventFile) && RemovableStorageFs.canRead(ueventFile)) {
                BufferedReader r = new BufferedReader(new FileReader(ueventFile));
                String l;
                String devname = null;
                while ((l = r.readLine()) != null) {
                    if (l.startsWith("DEVNAME=")) {
                        devname = l.substring("DEVNAME=".length()).trim();
                        break;
                    }
                }
                r.close();
                if (devname != null) {
                    if (devname.startsWith("mmcblk")) return "SD";
                    if (devname.startsWith("sd"))     return "USB";
                }
            }
        } catch (Exception e) {
            logDebug("classifyPublicVolume read failed for " + major + ":" + minor + ": " + e.getMessage());
        }

        // Signal 3: major-number fallback.
        if (major == 179) return "SD";
        if (major == 8 || (major >= 65 && major <= 71) || (major >= 128 && major <= 135)) return "USB";
        return null;
    }

    /**
     * Probe whether the given mount point is writable from app/daemon UID.
     * Java's File.canWrite() returns false on FUSE-bridged mounts that are
     * actually writable via shell, so we fall back to a touch+rm probe.
     */
    private boolean isMountWritable(String mountPath) {
        File dir = new File(mountPath);
        if (!RemovableStorageFs.exists(dir) || !RemovableStorageFs.isDirectory(dir)) return false;
        if (RemovableStorageFs.canWrite(dir)) return true;
        // Routed volumes are only reachable through the app: a shell touch would always fail.
        if (RemovableStorageFs.isRouted(dir)) return false;
        try {
            Process p = Runtime.getRuntime().exec(new String[]{
                "sh", "-c", com.overdrive.app.util.ScratchRoot.remap("touch " + mountPath + "/.overdrive_probe && rm " + mountPath + "/.overdrive_probe")
            });
            // 2s ceiling — touch/rm against a healthy FUSE mount returns in
            // single-digit ms; anything slower is a stuck filesystem and
            // should be treated as not-writable so we don't latch onto it.
            return waitForBounded(p, 2_000, "isMountWritable(" + mountPath + ")") == 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * Discover both SD card and USB drive paths in a single pass so they
     * can never alias each other. Replaces the old SD-only discovery
     * which would happily latch onto a USB stick when both were inserted
     * (the type-blind methods accepted any writable {@code public:} volume).
     *
     * Strategy:
     *   1. {@code sm list-volumes all} — walk every mounted public volume
     *      and classify by underlying block-device major number.
     *   2. BYD UUID prop ({@code sys.byd.mSdcardUuid}) as a tie-breaker
     *      for SD when sm didn't help.
     *   3. /proc/mounts vfat/exfat as final fallback, with the same
     *      major-number classifier applied to the source device.
     *
     * The legacy /storage/ blind scan and SD_CARD_PATHS catch-all are
     * removed — they were the source of the SD/USB confusion.
     */
    public void discoverVolumes() {
        if (writeFaultRemountClass != null && !mountLock.isHeldByCurrentThread()) {
            logDebug("discoverVolumes: a write-fault remount is running — skipping pass");
            return;
        }
        // Serialize against concurrent mount/discovery entrants so the staged→
        // committed field writes below (foundSd*/foundUsb* → sdCard*/usb*) can't
        // interleave with another pass into a torn commit. Reentrant: reached both
        // directly and from inside ensureVolumeMountedLocked (already holding the
        // lock) — Java intrinsic locks are reentrant, so both paths are safe.
        boolean sdBeforeLive, usbBeforeLive;
        String sdPathBefore, usbPathBefore;
        // Bounded + interruptible acquisition — see ensureVolumeMounted.
        // Discovery is a refresh, not a mutation request: if someone else
        // holds the lock they are ALREADY refreshing state, so skipping this
        // pass loses nothing.
        boolean lockHeld = false;
        try {
            lockHeld = mountLock.tryLock(
                DISCOVERY_LOCK_ACQUIRE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logWarn("discoverVolumes: interrupted while waiting for mountLock — skipping pass");
            return;
        }
        if (!lockHeld) {
            logWarn("discoverVolumes: mountLock not acquired within "
                + DISCOVERY_LOCK_ACQUIRE_TIMEOUT_MS + "ms (mount/discovery in progress)"
                + " — skipping pass, state will be fresh from the current holder");
            return;
        }
        try {
            // Live pre-pass accessibility — same stale-true rationale as the
            // ensureVolumeMounted wrapper (a system-side remount picked up by
            // discovery must register as a recovery even when the cached flag
            // never went false).
            sdPathBefore = sdCardPath;
            usbPathBefore = usbPath;
            sdBeforeLive = sdCardAvailable && sdCardPath != null && isPathLikelyMounted(sdCardPath);
            usbBeforeLive = usbAvailable && usbPath != null && isPathLikelyMounted(usbPath);
            discoverVolumesLocked();
        } finally {
            mountLock.unlock();
        }
        // Discovery-only entrants (API refresh, refreshSdCard, system-side
        // remount pickup) can ALSO flip availability — same centralized
        // transition notify as ensureVolumeMounted, outside the lock.
        notifyIfVolumeCameOnline(sdBeforeLive, usbBeforeLive, sdPathBefore, usbPathBefore,
            "discoverVolumes");
    }

    private void discoverVolumesLocked() {
        // Stage detection in local vars — only commit to fields on success.
        // Previously we nulled sdCardPath / sdCardAvailable at the top, which
        // meant any transient failure mid-detect (sm timeout, isMountWritable
        // false-positive under FUSE contention, /proc/mounts read error)
        // permanently wiped known-good state until the next watchdog tick.
        // Combined with B5 in the audit, that's the "finds it but can't
        // mount" failure mode the user reported: sm list-volumes correctly
        // returned the volume id, but isMountWritable's `touch+rm` probe
        // timed out under contention so the field was never assigned, and
        // the daemon ran the rest of the session thinking the SD was gone.
        String foundSdPath = null;
        boolean foundSdAvail = false;
        String foundUsbPath = null;
        boolean foundUsbAvail = false;

        // Track every mounted public volume we observed, even ones the
        // classifier couldn't bucket. Used by the single-volume tiebreaker
        // below to promote an ambiguously-typed lone volume to SD when no
        // physical USB stick is present (the v17-and-earlier "any writable
        // public volume → SD" behaviour, scoped to safe conditions).
        java.util.List<String[]> ambiguousMounts = new java.util.ArrayList<>();

        // Method 1: sm list-volumes all
        // Conclusive = the drain reached EOF AND sm exited 0. An incomplete
        // or failed enumeration can only prove PRESENCE (rows we did see),
        // never ABSENCE — the commit block below uses this flag to retain
        // previous state instead of clearing it on an inconclusive pass.
        boolean smEnumerationConclusive = false;
        // Per-row outcome of this pass, for the shadow-classify log only.
        StringBuilder smRows = new StringBuilder();
        try {
            // Bounded drain — see readProcessLinesBounded. This runs under
            // mountLock; an sm that hangs without closing its pipe used to
            // block the whole mount/discovery path on a bare readLine().
            Process listProcess = Runtime.getRuntime().exec(new String[]{"sm", "list-volumes", "all"});
            ProcessLines smList = readProcessLinesBounded(
                listProcess, false, 4_000, "sm list-volumes (discoverVolumes)");
            smEnumerationConclusive = smList.complete && smList.exitCode == 0;
            smRows.append("exit=").append(smList.exitCode).append(smList.complete ? "" : " partial");

            for (String line : smList.lines) {
                // Parse lines like: "public:8,97 mounted 3661-3064"
                line = line.trim();
                String[] parts = line.split("\\s+");
                if (parts.length >= 2) smRows.append(' ').append(parts[0]).append('/').append(parts[1]);
                if (!isPublicVolumeId(parts[0]) || !line.contains("mounted")) continue;
                if (parts.length < 3) continue;

                int[] dev = parsePublicVolumeDevice(parts[0]);
                if (dev == null) continue;
                int major = dev[0];
                int minor = dev[1];
                String volumeUuid = parts[2];
                String mountPath = "/storage/" + volumeUuid;
                // Use the cheap layered check — the expensive touch+rm probe
                // here was the source of the false-negative cascade. If a
                // public:* volume is in `mounted` state per `sm` AND the
                // path exists with positive StatFs, trust it.
                if (!isPathLikelyMounted(mountPath)) {
                    smRows.append("=not-live");
                    continue;
                }

                String klass = classifyPublicVolume(major, minor, volumeUuid);
                smRows.append('=').append(klass == null ? "unclassified" : klass);
                ambiguousMounts.add(new String[]{mountPath, volumeUuid,
                        klass == null ? "" : klass,
                        String.valueOf(major), String.valueOf(minor)});
                if ("SD".equals(klass) && !foundSdAvail) {
                    foundSdPath = mountPath;
                    foundSdAvail = true;
                    learnSdUuid(volumeUuid);
                    logInfo("Found SD card via sm list-volumes (" + major + ":" + minor + "): " + mountPath);
                } else if ("USB".equals(klass) && !foundUsbAvail) {
                    foundUsbPath = mountPath;
                    foundUsbAvail = true;
                    logInfo("Found USB drive via sm list-volumes (" + major + ":" + minor + "): " + mountPath);
                }
                // Keep iterating — both kinds may be present.
            }
        } catch (Exception e) {
            logDebug("Could not check sm list-volumes: " + e.getMessage());
            smRows.append(" threw ").append(e.getMessage());
        }

        // Method 2: BYD UUID prop is SD-specific. Only use if Method 1 missed SD.
        if (!foundSdAvail) {
            String sdUuid = getSystemProperty("sys.byd.mSdcardUuid");
            if (sdUuid != null && !sdUuid.isEmpty()) {
                String uuidPath = "/storage/" + sdUuid;
                if (isPathLikelyMounted(uuidPath) && !uuidPath.equals(foundUsbPath)) {
                    foundSdPath = uuidPath;
                    foundSdAvail = true;
                    learnSdUuid(sdUuid);
                    logInfo("Found SD card via BYD UUID: " + uuidPath);
                }
            }
        }

        // Method 3: /proc/mounts for vfat/exfat — classify the source device
        // by its base name (mmcblk* → SD, sd* → USB) before claiming it.
        if (!foundSdAvail || !foundUsbAvail) {
            try {
                BufferedReader reader = new BufferedReader(new FileReader("/proc/mounts"));
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.contains("vfat") && !line.contains("exfat")) continue;
                    String[] parts = line.split("\\s+");
                    if (parts.length < 2) continue;
                    String source = parts[0];      // e.g., /dev/block/mmcblk1p1 or /dev/block/sda1
                    String mountPoint = parts[1];
                    if (mountPoint.startsWith("/mnt/vendor") || mountPoint.startsWith("/firmware") ||
                        mountPoint.equals("/boot") || mountPoint.startsWith("/cache")) {
                        continue;
                    }
                    if (!isPathLikelyMounted(mountPoint)) continue;

                    // Strip /dev/block/ prefix and trailing partition number.
                    String base = source;
                    int slash = base.lastIndexOf('/');
                    if (slash >= 0) base = base.substring(slash + 1);
                    // base now like "mmcblk1p1" or "sda1"
                    String klass = null;
                    if (base.startsWith("mmcblk")) klass = "SD";
                    else if (base.startsWith("sd")) klass = "USB";

                    if ("SD".equals(klass) && !foundSdAvail && !mountPoint.equals(foundUsbPath)) {
                        foundSdPath = mountPoint;
                        foundSdAvail = true;
                        logInfo("Found SD card via /proc/mounts (" + source + "): " + mountPoint);
                    } else if ("USB".equals(klass) && !foundUsbAvail && !mountPoint.equals(foundSdPath)) {
                        foundUsbPath = mountPoint;
                        foundUsbAvail = true;
                        logInfo("Found USB drive via /proc/mounts (" + source + "): " + mountPoint);
                    }
                }
                reader.close();
            } catch (Exception e) {
                logDebug("Could not parse /proc/mounts: " + e.getMessage());
            }
        }

        // Method 4: single-volume tiebreaker (v17 behaviour, scoped).
        // Affected firmwares route the SD slot through a SCSI/USB bridge so
        // the kernel surfaces it as DEVNAME=sd*, major 8 — indistinguishable
        // from a real USB stick to classifyPublicVolume(). On those vehicles
        // the BYD prop is also empty, so Method 2 can't help, and the v17
        // permissive "any writable public volume → SD" code path was lost in
        // the type-discriminating rewrite. Recover for the unambiguous case:
        //   - SD still not found
        //   - exactly one mounted public volume observed by Method 1
        //   - EITHER no physical USB device attached (per /sys/bus/usb/devices)
        //     OR the firmware positively reports a card in the SD slot
        //     (isSdCardPhysicallyPresent → sys.byd.isSDExist / mmc_host).
        // The isSdCardPhysicallyPresent() leg is the regression fix for
        // SCSI-bridged readers: on those the SD reader ITSELF enumerates as a
        // USB mass-storage device, so isUsbDeviceAttached() is permanently
        // true and this tiebreaker never armed even with the SD as the lone
        // volume. Gating the new leg on the firmware SD-present signal keeps a
        // lone REAL USB stick (isSDExist=false, no mmc_host entry) from being
        // mispromoted to SD — that case still falls through, exactly as today.
        // Then the lone volume is, by elimination, the SD slot.
        boolean m4NoUsb = !isUsbDeviceAttached();
        if (!foundSdAvail && ambiguousMounts.size() == 1
                && (m4NoUsb || isSdCardPhysicallyPresent())) {
            String[] only = ambiguousMounts.get(0);
            String mountPath = only[0];
            String volumeUuid = only[1];
            // If we already classed this as USB above, demote it — we now
            // know it's the only volume and (no real USB present, or the
            // firmware says the slot is the SD card).
            if (mountPath.equals(foundUsbPath)) {
                foundUsbPath = null;
                foundUsbAvail = false;
            }
            foundSdPath = mountPath;
            foundSdAvail = true;
            learnSdUuid(volumeUuid);
            logInfo("Found SD card via single-volume tiebreaker ("
                    + (m4NoUsb ? "no USB attached" : "firmware SD-present, bridged reader") + "): "
                    + mountPath + " [" + only[3] + ":" + only[4]
                    + ", classifier=" + (only[2].isEmpty() ? "ambiguous" : only[2]) + "]");
        }

        // Method 4b: USB-OTG-prop elimination (regression fix for the
        // two-major-8 case: a SCSI-bridged SD card (8:97) AND a real USB
        // stick (8:113) mounted at the same time). classifyPublicVolume()
        // buckets BOTH as "USB" when sys.byd.mSdcardUuid is momentarily empty
        // (the ACC-cycle unmount window) AND no learned UUID exists yet, so
        // Method 1 finds no SD; Method 4 can't help because there are two
        // volumes, not one. Use the firmware's OWN USB-OTG identifier
        // (sys.byd.mUsbotgUuid, symmetric to mSdcardUuid) to name the real
        // USB, then the single remaining mounted volume is the SD by
        // elimination. Strictly additive and positive-evidence-only:
        //   - SD still not found
        //   - firmware names a USB-OTG uuid AND that volume is actually
        //     mounted right now (otgSeen → the firmware view is LIVE, not
        //     stale), so we never act on a phantom USB identity
        //   - exactly one OTHER mounted volume remains
        //   - firmware confirms a card is in the SD slot
        //     (isSdCardPhysicallyPresent) — this guard stops the exotic
        //     "two USB sticks via a hub, no SD" layout from promoting the
        //     second stick to SD.
        if (!foundSdAvail && !ambiguousMounts.isEmpty()) {
            String otgUuid = getSystemProperty("sys.byd.mUsbotgUuid");
            // Contradictory-firmware guard: if the OTG prop names the SAME uuid
            // the firmware (or our learned record) calls the SD card, the props
            // are internally inconsistent. Acting would EXCLUDE the SD as "OTG"
            // and promote the real USB stick to SD (a persisted SD/USB swap via
            // learnSdUuid). Refuse Method 4b in that case and let the safer
            // signals / fallback handle it.
            String sdUuidProp = getSystemProperty("sys.byd.mSdcardUuid");
            String learnedSd = readLearnedSdUuid();
            boolean otgContradictsSd = otgUuid != null && !otgUuid.isEmpty()
                    && ((sdUuidProp != null && otgUuid.equalsIgnoreCase(sdUuidProp))
                        || (learnedSd != null && !learnedSd.isEmpty()
                            && otgUuid.equalsIgnoreCase(learnedSd)));
            if (otgContradictsSd) {
                logWarn("Method 4b skipped: sys.byd.mUsbotgUuid (" + otgUuid
                        + ") collides with the SD uuid (prop=" + sdUuidProp
                        + ", learned=" + learnedSd + ") — contradictory firmware, not eliminating");
            }
            if (!otgContradictsSd && otgUuid != null && !otgUuid.isEmpty()) {
                boolean otgSeen = false;
                java.util.List<String[]> nonOtg = new java.util.ArrayList<>();
                for (String[] m : ambiguousMounts) {
                    if (otgUuid.equalsIgnoreCase(m[1])) otgSeen = true;
                    else nonOtg.add(m);
                }
                if (otgSeen && nonOtg.size() == 1 && isSdCardPhysicallyPresent()) {
                    String[] sd = nonOtg.get(0);
                    String mountPath = sd[0];
                    String volumeUuid = sd[1];
                    // Pin the firmware-named volume as the USB (it may have
                    // been the one Method 1 latched as foundUsbPath, or none).
                    String otgPath = "/storage/" + otgUuid;
                    if (isPathLikelyMounted(otgPath)) {
                        foundUsbPath = otgPath;
                        foundUsbAvail = true;
                    }
                    // Don't let the SD volume also masquerade as USB.
                    if (mountPath.equals(foundUsbPath)) {
                        foundUsbPath = null;
                        foundUsbAvail = false;
                    }
                    foundSdPath = mountPath;
                    foundSdAvail = true;
                    learnSdUuid(volumeUuid);
                    logInfo("Found SD card via USB-OTG elimination (firmware names "
                            + otgUuid + " as USB-OTG, SD-present confirmed): " + mountPath
                            + " [" + sd[3] + ":" + sd[4]
                            + ", classifier=" + (sd[2].isEmpty() ? "ambiguous" : sd[2]) + "]");
                }
            }
        }

        // INCONCLUSIVE-ENUMERATION retention (audit: incomplete sm output
        // must not clear valid state). The staging protects a found volume
        // from a later transient failure, but a volume NOT found this pass
        // still gets committed as gone — correct when the enumeration was
        // conclusive (card really pulled), wrong when `sm` timed out or
        // exited non-zero and Methods 2/3/4 happened to miss too. Retain the
        // previous state in that case, but ONLY if the old path still proves
        // live via the bounded StatFs probe — a genuinely pulled card fails
        // the probe and clears exactly as before, regardless of sm's exit.
        if (!foundSdAvail && sdCardAvailable && !smEnumerationConclusive
                && sdCardPath != null && isPathLikelyMounted(sdCardPath)) {
            foundSdPath = sdCardPath;
            foundSdAvail = true;
            logWarn("discoverVolumes: sm enumeration inconclusive and SD not re-found — "
                + "retaining previous live state at " + sdCardPath);
        }
        if (!foundUsbAvail && usbAvailable && !smEnumerationConclusive
                && usbPath != null && isPathLikelyMounted(usbPath)) {
            foundUsbPath = usbPath;
            foundUsbAvail = true;
            logWarn("discoverVolumes: sm enumeration inconclusive and USB not re-found — "
                + "retaining previous live state at " + usbPath);
        }

        // Commit results atomically. Volumes that disappeared since the last
        // detection do go from non-null → null here; that's correct behavior
        // (the card was actually pulled). What we avoid is the transient-
        // failure case where Method 1 found the card via sm list-volumes
        // but Method 1's writability probe timed out — without staging, that
        // would have nulled state mid-walk and Method 2/3 wouldn't recover
        // because they branch on `!sdCardAvailable` (now `!foundSdAvail`,
        // which preserved the success).
        sdCardPath = foundSdPath;
        sdCardAvailable = foundSdAvail;
        usbPath = foundUsbPath;
        usbAvailable = foundUsbAvail;

        if (!sdCardAvailable) logDebug("No writable SD card found");
        if (!usbAvailable) logDebug("No writable USB drive found");

        // Shadow-mode framework classifier — log-only, never alters the
        // verdict committed above. Hands the cascade verdict to a
        // SINGLE-FLIGHT background worker: the getVolumes() Binder call is
        // unbounded and this method runs under mountLock (including
        // synchronously in the constructor), so the enumeration must never
        // execute inline here. See logShadowVolumeClassification.
        logShadowVolumeClassification(foundSdPath, foundUsbPath, smRows.toString());
    }

    // ============= Shadow-mode framework volume classifier =============
    // (audit: SD-outage review, recommendation 1 — land shadow-mode first.)
    //
    // Reads the platform's OWN volume classification via reflection:
    //   android.os.storage.StorageManager.getVolumes()
    //     → VolumeInfo (TYPE_PUBLIC=0, STATE_MOUNTED=2)
    //     → getDisk() → DiskInfo.isSd() / isUsb()
    // DiskInfo's flags are set by vold from the real sysfs topology — the
    // single discriminator this class's 3-signal cascade + Method 4/4b +
    // learned-uuid file exist to approximate, and the same source BYD's own
    // sentry recorder (com.byd.sentrymode) trusts. It classifies the
    // SCSI/USB-bridged SD reader (major 8, DEVNAME=sd*) correctly by
    // construction.
    //
    // This is STRICTLY an observer: it logs the framework verdict next to the
    // shell-cascade verdict committed by discoverVolumesLocked, so one drive
    // cycle of logs shows whether they agree — the promotion decision to make
    // it the primary detector happens only after that evidence, never here.
    // Also logs the two vendor presence props (sys.byd.isSDExist /
    // sys.byd.isUSBExist) for the same evidence trail. NOTE deliberately NOT
    // used as a gate: on the affected fleet isSDExist reads 'false' for a
    // seated bridged card during the ACC-OFF rail collapse (see
    // AccSentryDaemon's reactive SD-rail recovery), which is exactly the
    // window where detection must still run.
    //
    // Hidden-API: getVolumes/VolumeInfo/DiskInfo are @hide. bypass() rides
    // the existing HiddenApiBypass (already used by CarPropertyBridge /
    // AutoServiceBridge in this process). Every reflective step is inside a
    // catch-all; on any failure the shadow log degrades to a single debug
    // line and the real detector is untouched.

    // Rate limit + change detection for the shadow log: full verdict at most
    // once per minute, but ALWAYS when it changed (agreement flips are the
    // interesting events).
    private static final long SHADOW_CLASSIFY_INTERVAL_MS = 60_000L;
    private volatile long lastShadowClassifyAtMs = 0;
    private volatile String lastShadowVerdict = null;
    // Single-flight latch (audit: shadow detection is not zero-risk). The
    // getVolumes() Binder call is unbounded; if it wedges, the latch stays
    // held and NO further worker threads spawn — discovery keeps running
    // untouched, we just stop producing shadow logs until it returns.
    private final java.util.concurrent.atomic.AtomicBoolean shadowClassifyInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** Fire-and-forget dispatcher — safe to call under mountLock. */
    private void logShadowVolumeClassification(String cascadeSdPath, String cascadeUsbPath,
            String cascadeSmRows) {
        if (!shadowClassifyInFlight.compareAndSet(false, true)) return;
        try {
            Thread t = new Thread(() -> {
                try {
                    shadowClassifyWorker(cascadeSdPath, cascadeUsbPath, cascadeSmRows);
                } catch (Throwable th) {
                    logDebug("shadow-classify unavailable: " + th.getMessage());
                } finally {
                    shadowClassifyInFlight.set(false);
                }
            }, "ShadowVolClassify");
            t.setDaemon(true);
            t.start();
        } catch (Throwable spawnFailure) {
            shadowClassifyInFlight.set(false);
        }
    }

    private void shadowClassifyWorker(String cascadeSdPath, String cascadeUsbPath,
            String cascadeSmRows) {
        try {
            long now = System.currentTimeMillis();
            android.content.Context ctx = com.overdrive.app.daemon.CameraDaemon.getAppContext();
            if (ctx == null) return;  // UI process / early boot — no shadow data.

            try { com.overdrive.app.shell.HiddenApiBypass.INSTANCE.bypass(); }
            catch (Throwable ignored) {}

            Object smSvc = ctx.getSystemService(android.content.Context.STORAGE_SERVICE);
            if (smSvc == null) return;
            java.util.List<?> volumes = (java.util.List<?>)
                    smSvc.getClass().getMethod("getVolumes").invoke(smSvc);
            if (volumes == null) return;

            String fwSdPath = null;
            String fwUsbPath = null;
            // Classification independent of mount state (audit: unmounted SD
            // produced a false "agree"): an UNMOUNTED SD volume leaves
            // fwSdPath null, and a cascade that also found nothing compared
            // null == null as agreement — masking exactly the ACC-OFF
            // unmount window the shadow test exists to observe. Track "the
            // framework sees an SD/USB-classified volume AT ALL" (any state)
            // separately from "…and it is mounted at this path".
            String fwSdAnyId = null;   // volume id of an SD-disk volume in ANY state
            String fwUsbAnyId = null;
            StringBuilder rows = new StringBuilder();
            for (Object vi : volumes) {
                int type = (Integer) vi.getClass().getMethod("getType").invoke(vi);
                if (type != 0) continue;  // TYPE_PUBLIC only
                int state = (Integer) vi.getClass().getMethod("getState").invoke(vi);
                // getId() is the handle `sm mount` needs, and
                // getFsUuid() survives while the volume is UNMOUNTED (when
                // getPath() is null) — both are logged for every public row
                // so the evidence trail covers the unmounted/ejected states,
                // not just the happy path.
                String id = String.valueOf(vi.getClass().getMethod("getId").invoke(vi));
                Object fsUuidObj = vi.getClass().getMethod("getFsUuid").invoke(vi);
                String fsUuid = fsUuidObj != null ? String.valueOf(fsUuidObj) : null;
                Object pathObj = vi.getClass().getMethod("getPath").invoke(vi);
                String path = pathObj != null ? String.valueOf(pathObj) : null;
                Object disk = vi.getClass().getMethod("getDisk").invoke(vi);
                boolean fwIsSd = disk != null
                        && (Boolean) disk.getClass().getMethod("isSd").invoke(disk);
                boolean fwIsUsb = disk != null
                        && (Boolean) disk.getClass().getMethod("isUsb").invoke(disk);
                rows.append(" [").append(id).append(" state=").append(state)
                        .append(disk == null ? " disk=null" : (fwIsSd ? " SD" : (fwIsUsb ? " USB" : " ?")))
                        .append(" fsUuid=").append(fsUuid)
                        .append(" path=").append(path).append(']');
                if (fwIsSd && fwSdAnyId == null) fwSdAnyId = id + "@state" + state;
                if (fwIsUsb && fwUsbAnyId == null) fwUsbAnyId = id + "@state" + state;
                if (state == 2 && path != null) {  // STATE_MOUNTED
                    if (fwIsSd && fwSdPath == null) fwSdPath = path;
                    else if (fwIsUsb && fwUsbPath == null) fwUsbPath = path;
                }
            }

            String sdExist = getSystemProperty("sys.byd.isSDExist");
            String usbExist = getSystemProperty("sys.byd.isUSBExist");
            String sdCompare = compareShadowVerdict(fwSdPath, fwSdAnyId, cascadeSdPath);
            String usbCompare = compareShadowVerdict(fwUsbPath, fwUsbAnyId, cascadeUsbPath);
            boolean anyDisagree = sdCompare.startsWith("DIS") || usbCompare.startsWith("DIS");
            String verdict = "shadow-classify:"
                    + " fwSd=" + fwSdPath + " fwSdAny=" + fwSdAnyId
                    + " cascadeSd=" + cascadeSdPath + " (" + sdCompare + ")"
                    + " | fwUsb=" + fwUsbPath + " fwUsbAny=" + fwUsbAnyId
                    + " cascadeUsb=" + cascadeUsbPath + " (" + usbCompare + ")"
                    + " | isSDExist=" + sdExist + " isUSBExist=" + usbExist
                    + " | volumes:" + rows;
            // Detail only for a mounted volume the cascade missed under BOTH classes.
            boolean missedSd = fwSdPath != null
                    && !fwSdPath.equals(cascadeSdPath) && !fwSdPath.equals(cascadeUsbPath);
            boolean missedUsb = fwUsbPath != null
                    && !fwUsbPath.equals(cascadeUsbPath) && !fwUsbPath.equals(cascadeSdPath);
            if (missedSd || missedUsb) {
                verdict += " | mSdcardUuid=" + getSystemProperty("sys.byd.mSdcardUuid")
                        + " mUsbotgUuid=" + getSystemProperty("sys.byd.mUsbotgUuid")
                        + " | sm: " + cascadeSmRows;
                if (missedSd) verdict += " | probe " + fwSdPath + ": " + describeMountProbe(fwSdPath);
                if (missedUsb) verdict += " | probe " + fwUsbPath + ": " + describeMountProbe(fwUsbPath);
            }

            boolean changed = !verdict.equals(lastShadowVerdict);
            if (changed || (now - lastShadowClassifyAtMs) >= SHADOW_CLASSIFY_INTERVAL_MS) {
                if (anyDisagree) logWarn(verdict);
                else logInfo(verdict);
                lastShadowVerdict = verdict;
                lastShadowClassifyAtMs = now;
            }
        } catch (Throwable t) {
            logDebug("shadow-classify unavailable: " + t.getMessage());
        }
    }

    /**
     * Three-state comparison of framework vs cascade for one volume class:
     * "agree" only when both produced the same affirmative answer or both
     * saw NO volume of the class at all; "inconclusive-unmounted" when the
     * framework sees a volume of the class in a non-mounted state and the
     * cascade found nothing (null == null here is NOT agreement — the
     * classifiers were never actually tested against each other);
     * "DISAGREE-*" otherwise.
     */
    private static String compareShadowVerdict(String fwMountedPath, String fwAnyId, String cascadePath) {
        if (fwMountedPath != null && fwMountedPath.equals(cascadePath)) return "agree";
        if (fwMountedPath == null && cascadePath == null) {
            return fwAnyId == null ? "agree-absent" : "inconclusive-unmounted";
        }
        if (fwMountedPath == null) return "DISAGREE-cascade-only";
        if (cascadePath == null) return "DISAGREE-fw-only";
        return "DISAGREE-different-paths";
    }

    /** The {@link #isPathLikelyMounted} checks, itemised for the shadow log. */
    private static String describeMountProbe(String path) {
        File d = new File(path);
        boolean exists = RemovableStorageFs.exists(d);
        boolean dir = exists && RemovableStorageFs.isDirectory(d);
        String totalBytes;
        try {
            totalBytes = dir ? String.valueOf(RemovableStorageFs.statFsTotalBytes(path)) : "-";
        } catch (Throwable t) {
            totalBytes = "threw " + t.getMessage();
        }
        return "exists=" + exists + " dir=" + dir + " totalBytes=" + totalBytes
                + " canWrite=" + (dir && RemovableStorageFs.canWrite(d));
    }

    // Budget for a single isPathLikelyMounted probe. A healthy mount answers
    // stat/statfs in microseconds; only a wedged FUSE volume takes longer, and
    // for that case "not mounted" is the correct verdict anyway.
    private static final long PATH_MOUNT_PROBE_TIMEOUT_MS = 2_000L;

    // Circuit breaker for wedged paths (audit: timed-out probes leak
    // threads). A probe thread blocked in the kernel is uninterruptible;
    // spawning a fresh one per call (watchdog tick + several per discovery
    // pass) accumulates an unbounded pile of stuck threads against the same
    // dead volume. After a timeout the path is marked wedged for this window
    // and probes short-circuit to false; additionally at most ONE probe
    // thread may be outstanding per path — while it's stuck, callers get an
    // immediate false instead of a sibling thread.
    private static final long PATH_PROBE_CIRCUIT_OPEN_MS = 60_000L;
    private final java.util.concurrent.ConcurrentHashMap<String, Thread> pathProbeInFlight =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, Long> pathProbeWedgedUntilMs =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Cheap mount-liveness check for any path. Same layered logic as
     * {@link #isSdCardLikelyMounted} but for arbitrary mount points.
     * StatFs + canWrite, no shell fork.
     *
     * <p>FIX (audit: SD-outage review): every syscall in this probe —
     * exists(), isDirectory(), the StatFs constructor, canWrite() — can block
     * INDEFINITELY in the kernel on a wedged FUSE-bridged SD/USB volume, and
     * this method is called from ensureVolumeMounted while holding mountLock.
     * A single stuck probe then wedges the entire mount/discovery path (the
     * 15s watchdog, ACC remounts, storage-type changes all serialize on
     * mountLock). Run the probe on a bounded daemon thread instead — same
     * idiom as GpuSurveillancePipeline.ensureStorageReadyBounded. On timeout
     * the volume is treated as not mounted (correct: a mount that can't
     * answer statfs in {@link #PATH_MOUNT_PROBE_TIMEOUT_MS} isn't usable),
     * and the abandoned probe thread holds no locks, so it is harmless and
     * reaped when the volume recovers. */
    private boolean isPathLikelyMounted(String path) {
        if (path == null) return false;
        long now = System.currentTimeMillis();

        // Circuit open? Short-circuit without touching the filesystem.
        Long wedgedUntil = pathProbeWedgedUntilMs.get(path);
        if (wedgedUntil != null) {
            if (now < wedgedUntil) return false;
            pathProbeWedgedUntilMs.remove(path, wedgedUntil);
        }

        // Previous probe for this path still stuck in the kernel? Don't add
        // a sibling — report unmounted until it either completes or the
        // volume recovers. (Benign race: two callers can both pass this
        // check and spawn twice; the count is bounded by concurrent callers,
        // not by time, which is what matters for the leak.)
        Thread prior = pathProbeInFlight.get(path);
        if (prior != null && prior.isAlive()) return false;

        final boolean[] ok = {false};
        Thread probe = new Thread(() -> {
            try {
                File d = new File(path);
                if (!RemovableStorageFs.exists(d) || !RemovableStorageFs.isDirectory(d)) return;
                if (RemovableStorageFs.statFsTotalBytes(path) <= 0) return;
                ok[0] = RemovableStorageFs.canWrite(d);
            } catch (Throwable ignored) {
                // ok stays false
            } finally {
                pathProbeInFlight.remove(path, Thread.currentThread());
            }
        }, "PathMountProbe");
        probe.setDaemon(true);
        pathProbeInFlight.put(path, probe);
        probe.start();
        try {
            probe.join(PATH_MOUNT_PROBE_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (probe.isAlive()) {
            pathProbeWedgedUntilMs.put(path, now + PATH_PROBE_CIRCUIT_OPEN_MS);
            logWarn("isPathLikelyMounted(" + path + "): probe exceeded "
                + PATH_MOUNT_PROBE_TIMEOUT_MS + "ms (volume likely wedged) — treating as"
                + " unmounted and opening circuit for " + (PATH_PROBE_CIRCUIT_OPEN_MS / 1000) + "s");
            return false;
        }
        return ok[0];
    }
    
    /**
     * Get Android system property via reflection or shell.
     */
    private String getSystemProperty(String key) {
        try {
            // Try reflection first
            Class<?> systemProperties = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = systemProperties.getMethod("get", String.class, String.class);
            return (String) get.invoke(null, key, "");
        } catch (Exception e) {
            // Fall back to shell
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"getprop", key});
                BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream()));
                String line = reader.readLine();
                reader.close();
                waitForBounded(p, 1_000, "getprop " + key);
                return line != null ? line.trim() : "";
            } catch (Exception e2) {
                return "";
            }
        }
    }

    /**
     * Read the persisted UUID of the volume previously confirmed as SD. See
     * {@link #LEARNED_SD_UUID_FILE} for why this exists. Returns empty string
     * if no learned value (first boot, or file missing).
     */
    private String readLearnedSdUuid() {
        File f = new File(LEARNED_SD_UUID_FILE);
        if (!RemovableStorageFs.exists(f) || !RemovableStorageFs.canRead(f)) return "";
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line = r.readLine();
            return line != null ? line.trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Persist the UUID of a volume just confirmed as SD. Idempotent — re-writes
     * are cheap and harmless. We only record on a successful mount, so this
     * value only ever describes a real, working SD card.
     */
    private void learnSdUuid(String uuid) {
        if (uuid == null || uuid.isEmpty()) return;
        if (uuid.equalsIgnoreCase(readLearnedSdUuid())) return;  // unchanged, skip write
        try (java.io.Writer w = new java.io.OutputStreamWriter(RemovableStorageFs.openOutput(new java.io.File(LEARNED_SD_UUID_FILE), false), java.nio.charset.StandardCharsets.UTF_8)) {
            w.write(uuid);
            // 0644 — daemon (UID 2000) writes, app process needs to read on
            // the rare path where it walks classifyPublicVolume itself.
            try { RemovableStorageFs.setReadable(new File(LEARNED_SD_UUID_FILE), true, false); } catch (Exception ignored) {}
            logInfo("Learned SD UUID for future classification: " + uuid);
        } catch (Exception e) {
            logDebug("learnSdUuid write failed: " + e.getMessage());
        }
    }


    /**
     * Initialize storage directories.
     * IMPORTANT: Sets world-readable permissions so the UI app can access recordings.
     */
    private void initDirectories() {
        // Initialize internal storage directories (always available)
        File internalBaseDir = new File(INTERNAL_BASE_DIR);
        if (!RemovableStorageFs.exists(internalBaseDir)) {
            boolean created = RemovableStorageFs.mkdirs(internalBaseDir);
            logInfo("Created internal base directory: " + INTERNAL_BASE_DIR + " (success=" + created + ")");
        }
        RemovableStorageFs.setReadable(internalBaseDir, true, false);
        RemovableStorageFs.setExecutable(internalBaseDir, true, false);
        
        internalRecordingsDir = new File(internalBaseDir, RECORDINGS_SUBDIR);
        if (!RemovableStorageFs.exists(internalRecordingsDir)) {
            boolean created = RemovableStorageFs.mkdirs(internalRecordingsDir);
            logInfo("Created internal recordings directory: " + internalRecordingsDir.getAbsolutePath() + " (success=" + created + ")");
        }
        RemovableStorageFs.setReadable(internalRecordingsDir, true, false);
        RemovableStorageFs.setExecutable(internalRecordingsDir, true, false);
        
        internalSurveillanceDir = new File(internalBaseDir, SURVEILLANCE_SUBDIR);
        if (!RemovableStorageFs.exists(internalSurveillanceDir)) {
            boolean created = RemovableStorageFs.mkdirs(internalSurveillanceDir);
            logInfo("Created internal surveillance directory: " + internalSurveillanceDir.getAbsolutePath() + " (success=" + created + ")");
        }
        RemovableStorageFs.setReadable(internalSurveillanceDir, true, false);
        RemovableStorageFs.setExecutable(internalSurveillanceDir, true, false);
        
        internalProximityDir = new File(internalBaseDir, PROXIMITY_SUBDIR);
        if (!RemovableStorageFs.exists(internalProximityDir)) {
            boolean created = RemovableStorageFs.mkdirs(internalProximityDir);
            logInfo("Created internal proximity directory: " + internalProximityDir.getAbsolutePath() + " (success=" + created + ")");
        }
        RemovableStorageFs.setReadable(internalProximityDir, true, false);
        RemovableStorageFs.setExecutable(internalProximityDir, true, false);
        
        internalTripsDir = new File(internalBaseDir, TRIPS_SUBDIR);
        if (!RemovableStorageFs.exists(internalTripsDir)) {
            boolean created = RemovableStorageFs.mkdirs(internalTripsDir);
            logInfo("Created internal trips directory: " + internalTripsDir.getAbsolutePath() + " (success=" + created + ")");
        }
        RemovableStorageFs.setReadable(internalTripsDir, true, false);
        RemovableStorageFs.setExecutable(internalTripsDir, true, false);
        
        // Initialize SD card and USB directories if available
        initSdCardDirectories();
        initUsbDirectories();
    }

    /**
     * Initialize SD card directories if SD card is available.
     */
    private void initSdCardDirectories() {
        if ("SD".equals(writeFaultRemountClass) && !mountLock.isHeldByCurrentThread()) return;
        // Under mountLock: this reads the (sdCardAvailable, sdCardPath) pair and
        // derives the sdCard*Dir fields from it. It is called both from inside the
        // locked mount/discovery path (reentrant — already holds the lock) AND from
        // unlocked callers (ensureStorageReady, refreshSdCard, the constructor, the
        // watchdog success branch). Without the lock, an unlocked caller could
        // observe a half-committed (available=true, path=null) pair mid-remount and
        // null the derived dirs — leaving the recorder pointed at internal even
        // after the card is back. Serializing here keeps the derived dirs coherent
        // with the same critical section that commits their source-of-truth pair.
        mountLock.lock();
        try {
            if (!sdCardAvailable || sdCardPath == null) {
                sdCardRecordingsDir = null;
                sdCardSurveillanceDir = null;
                sdCardProximityDir = null;
                sdCardTripsDir = null;
                return;
            }
            File[] dirs = initVolumeDirectories(sdCardPath, "SD card");
            if (dirs != null) {
                sdCardRecordingsDir   = dirs[0];
                sdCardSurveillanceDir = dirs[1];
                sdCardProximityDir    = dirs[2];
                sdCardTripsDir        = dirs[3];
            }
        } finally {
            mountLock.unlock();
        }
    }

    /**
     * Initialize USB directories if USB drive is available.
     */
    private void initUsbDirectories() {
        if ("USB".equals(writeFaultRemountClass) && !mountLock.isHeldByCurrentThread()) return;
        // Under mountLock — same rationale as initSdCardDirectories (keep the
        // derived usb*Dir fields coherent with the locked (usbAvailable, usbPath)
        // commit; reentrant for the in-lock callers).
        mountLock.lock();
        try {
            if (!usbAvailable || usbPath == null) {
                usbRecordingsDir = null;
                usbSurveillanceDir = null;
                usbProximityDir = null;
                usbTripsDir = null;
                return;
            }
            File[] dirs = initVolumeDirectories(usbPath, "USB");
            if (dirs != null) {
                usbRecordingsDir   = dirs[0];
                usbSurveillanceDir = dirs[1];
                usbProximityDir    = dirs[2];
                usbTripsDir        = dirs[3];
            }
        } finally {
            mountLock.unlock();
        }
    }

    // Budget for the whole mkdirs+chmod walk of one volume's directory tree.
    // Healthy mounts finish in single-digit milliseconds; only a wedged FUSE
    // bridge blocks, and for that case giving up (keep previous dir fields,
    // watchdog retries) beats holding mountLock indefinitely.
    private static final long VOLUME_DIR_INIT_TIMEOUT_MS = 5_000L;

    /**
     * Build {@code <volumePath>/Overdrive/{recordings,surveillance,proximity,trips}}
     * with world rwx so the app UID can read them. Returns the four dirs in
     * order, or null if the base couldn't be created — or if the walk didn't
     * finish within {@link #VOLUME_DIR_INIT_TIMEOUT_MS}.
     *
     * <p>FIX (audit: FUSE wedge under mountLock): every mkdirs / setReadable /
     * exists here is an uninterruptible kernel call on the target volume, and
     * both callers hold {@code mountLock}. Bounded-join idiom: the worker does
     * ONLY filesystem work and hands back the computed dirs; the caller (still
     * under the lock) commits fields only on an in-time result. A timed-out
     * worker holds no locks — if it eventually finishes, it created some
     * directories (idempotent, harmless) and its result is discarded.
     */
    private File[] initVolumeDirectories(String volumePath, String label) {
        final File[][] result = new File[1][];
        Thread worker = new Thread(() -> {
            result[0] = initVolumeDirectoriesUnbounded(volumePath, label);
        }, "VolumeDirInit-" + label.replace(' ', '_'));
        worker.setDaemon(true);
        worker.start();
        try {
            worker.join(VOLUME_DIR_INIT_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        if (worker.isAlive()) {
            logWarn("initVolumeDirectories(" + label + "): directory walk exceeded "
                + VOLUME_DIR_INIT_TIMEOUT_MS + "ms (volume likely wedged) — keeping previous dirs");
            return null;
        }
        return result[0];
    }

    private File[] initVolumeDirectoriesUnbounded(String volumePath, String label) {
        File base = new File(volumePath, "Overdrive");
        boolean baseCreated = RemovableStorageFs.mkdirs(base);
        if (!RemovableStorageFs.exists(base)) {
            logError("Failed to create " + label + " base directory: " + base.getAbsolutePath());
            return null;
        }
        if (baseCreated) {
            logInfo("Created " + label + " base directory: " + base.getAbsolutePath());
        }
        RemovableStorageFs.setReadable(base, true, false);
        RemovableStorageFs.setWritable(base, true, false);
        RemovableStorageFs.setExecutable(base, true, false);

        File rec = makeChildDir(base, RECORDINGS_SUBDIR, label + " recordings");
        File surv = makeChildDir(base, SURVEILLANCE_SUBDIR, label + " surveillance");
        File prox = makeChildDir(base, PROXIMITY_SUBDIR, label + " proximity");
        File trips = makeChildDir(base, TRIPS_SUBDIR, label + " trips");

        if (surv != null && RemovableStorageFs.exists(surv) && !RemovableStorageFs.canWrite(surv)) {
            logError(label + " surveillance directory exists but is not writable: " + surv.getAbsolutePath());
        }
        return new File[]{rec, surv, prox, trips};
    }

    private File makeChildDir(File parent, String name, String label) {
        File dir = new File(parent, name);
        boolean created = RemovableStorageFs.mkdirs(dir);
        if (!RemovableStorageFs.exists(dir)) {
            logError("Failed to create " + label + " directory: " + dir.getAbsolutePath());
            return dir;
        }
        if (created) {
            logInfo("Created " + label + " directory: " + dir.getAbsolutePath());
        }
        RemovableStorageFs.setReadable(dir, true, false);
        RemovableStorageFs.setWritable(dir, true, false);
        RemovableStorageFs.setExecutable(dir, true, false);
        return dir;
    }
    
    /**
     * Resolve the active directory for one (category, type) pair, falling
     * back to internal when the requested external volume isn't ready.
     * Logs the fallback only when we actually downgraded (else the boot path
     * spams "fell back" lines for users who never selected SD/USB).
     *
     * <p>Returns a small holder so the caller can log both the configured
     * type AND the resolved type. The previous API returned only the File,
     * forcing the caller to log the configured enum even when we'd
     * downgraded — the resulting log line ("Trips using SD_CARD:
     * /storage/emulated/0/...") was actively misleading on Seal trims with
     * no SD slot.
     */
    private static final class ResolvedDir {
        final File dir;
        final StorageType resolved;
        ResolvedDir(File dir, StorageType resolved) {
            this.dir = dir;
            this.resolved = resolved;
        }
    }

    private ResolvedDir resolveActive(StorageType type,
                                      File internalDir, File sdDir, File usbDir,
                                      String label) {
        if (type == StorageType.SD_CARD) {
            if (sdCardAvailable && sdDir != null) {
                return new ResolvedDir(sdDir, StorageType.SD_CARD);
            }
            logWarn("SD card not available for " + label + ", falling back to internal storage");
            return new ResolvedDir(internalDir, StorageType.INTERNAL);
        }
        if (type == StorageType.USB) {
            if (usbAvailable && usbDir != null) {
                return new ResolvedDir(usbDir, StorageType.USB);
            }
            logWarn("USB not available for " + label + ", falling back to internal storage");
            return new ResolvedDir(internalDir, StorageType.INTERNAL);
        }
        return new ResolvedDir(internalDir, StorageType.INTERNAL);
    }

    /**
     * Reconcile a recorder's latched recordings output-dir override against
     * the CURRENT resolved storage state, at the instant the recorder is about
     * to consume it for a fresh recording.
     *
     * <p><b>Why this exists.</b> The volume watchdog pushes a one-shot
     * {@code setOutputDir} override onto the pano recorder: the SUCCESS branch
     * pushes the live SD/USB path, the FAILURE branch pushes the INTERNAL
     * fallback so segments keep landing somewhere while the external volume is
     * gone. That override outranks {@link #getRecordingsDir()} at consumption
     * time. But when an SD card comes back via the recording-start path's own
     * mount attempt (not a watchdog SUCCESS tick), nothing refreshes the
     * latched INTERNAL override — so the very next recording lands on internal
     * even though the configured SD remounted moments earlier (observed
     * 2026-06: SD back at 09:38:20.435, recording opened on internal 0.3s
     * later). This reconciles that stale latch.
     *
     * <p><b>Conservative by construction — no regression to the override
     * mechanism.</b> The override is redirected ONLY in the exact stale case:
     * the configured recordings volume is external AND it now resolves as
     * available again (the watchdog-FAILURE internal latch is obsolete). In
     * every other case the override is returned unchanged:
     * <ul>
     *   <li>override already equals the live target → unchanged;</li>
     *   <li>configured volume still resolves to internal (genuinely gone) →
     *       unchanged, so we never redirect a recording onto a volume we just
     *       resolved as unavailable;</li>
     *   <li>configured storage is INTERNAL → unchanged (no external latch is
     *       ever pushed in that mode).</li>
     * </ul>
     * Any failure falls back to returning the override as-is.
     *
     * <p>Safe to call at start-of-recording only (no in-flight segment to
     * split): the recorder guards on {@code recording==false} before this.
     *
     * <p><b>Thread-safety.</b> This runs on the recording-start thread while the
     * volume watchdog (a separate thread) and HTTP storage-setter threads mutate
     * the volume state. We (1) snapshot the configured type, per-class dirs and
     * availability flags under {@code recordingsCleanupLock} — the same lock the
     * recordings-category writers ({@code updateActiveDirectories}) take, which
     * gives this reader a happens-before edge to those writes and reads the
     * {availability, dir} pair as a consistent unit rather than a torn mix; and
     * (2) before actually redirecting, re-confirm the external volume is live
     * RIGHT NOW with the cheap fork-free liveness probe. Step (2) is the real
     * safety net: even if the snapshot's availability flag is momentarily stale
     * (card re-pulled since the watchdog last ran), the StatFs+canWrite probe
     * fails on the vanished mount and we keep the protective internal override
     * — so a stale read can never redirect a recording onto a dead SD/USB path.
     *
     * @param override the recorder's currently latched override (may be null)
     * @return the directory the recorder should actually use; {@code override}
     *         unchanged unless it is a confirmed-stale internal fallback AND the
     *         configured external volume is verified live at this instant
     */
    public File reconcileRecordingOverride(File override) {
        if (override == null) return null;
        try {
            // (1) Consistent snapshot under the recordings-category lock.
            final StorageType type;
            final File sdDir, usbDir;
            final boolean sdAvail, usbAvail;
            synchronized (recordingsCleanupLock) {
                type = recordingsStorageType;
                sdDir = sdCardRecordingsDir;
                usbDir = usbRecordingsDir;
                sdAvail = sdCardAvailable;
                usbAvail = usbAvailable;
            }

            // Internal mode never carries an external latch worth reconciling.
            if (type == StorageType.INTERNAL) return override;

            // Resolve the live external dir for the configured type, but only
            // if it currently resolves as available. If it doesn't, the volume
            // is genuinely gone — leave the protective override untouched.
            final File live;
            final boolean liveMounted;
            if (type == StorageType.SD_CARD) {
                if (!sdAvail || sdDir == null) return override;
                live = sdDir;
                liveMounted = isSdCardLikelyMounted();
            } else { // USB
                if (!usbAvail || usbDir == null) return override;
                live = usbDir;
                liveMounted = isUsbLikelyMounted();
            }

            // Already pointed at what we'd pick right now — nothing to do.
            if (live.getAbsolutePath().equals(override.getAbsolutePath())) {
                return override;
            }

            // (2) Ground-truth re-confirm: only redirect onto a volume that is
            // verifiably live at this instant. Neutralizes a stale availability
            // read — a re-pulled card fails this probe and we keep the override.
            if (!liveMounted) return override;

            logInfo("Recorder override reconciled: configured " + type
                + " is available again — redirecting stale override "
                + override.getAbsolutePath() + " → " + live.getAbsolutePath());
            return live;
        } catch (Throwable t) {
            logWarn("reconcileRecordingOverride failed, using override as-is: " + t.getMessage());
        }
        return override;
    }

    /**
     * ENOSPC fallback: given the directory a recorder is about to write into,
     * return an INTERNAL recordings directory instead if {@code targetDir}
     * lives on a configured EXTERNAL volume that is mounted-but-full (free
     * space below {@code reserveBytes}) AND internal storage has room.
     *
     * <p><b>Why this exists.</b> The existing fallback machinery
     * ({@link #resolveActive}, the volume watchdog, {@link
     * #reconcileRecordingOverride}) only redirects to internal when an external
     * volume is <em>unmounted</em> (availability flag false). A mounted-but-FULL
     * SD/USB volume is treated as "ready" everywhere, so the recorder retargets
     * it forever: every segment hits ENOSPC, the disk writer aborts after 5
     * failures and quarantines each clip as {@code .broken}, while
     * {@code modeActive} stays true — the "REC green, no file" permanent-death
     * case. This method closes that gap at the one place it matters: the
     * instant a recorder resolves its segment target.
     *
     * <p><b>One-directional and start-of-segment only.</b> It only ever
     * redirects external→internal (never internal→external), so it cannot
     * ping-pong a live session across volumes. Callers invoke it at
     * start-of-recording / start-of-segment, never mid-clip. When the external
     * volume frees space (retention reap) or is swapped, the next segment's
     * resolution naturally returns to it because {@link #getRecordingsDir()}
     * still points at the external dir — this method redirects a COPY of the
     * target for this segment, it does NOT mutate {@code recordingsDir}.
     *
     * <p><b>Conservative.</b> Returns {@code targetDir} unchanged when: target
     * is null; target is already internal (path under {@link
     * #INTERNAL_BASE_DIR}); StatFs on the target succeeds and shows enough free;
     * or internal itself lacks {@code reserveBytes}. If the target StatFs THROWS
     * (genuinely unmounted), this returns {@code targetDir} unchanged and leaves
     * recovery to the unmount path (watchdog / resolveActive / reconcile) —
     * this method's job is the FULL case, not the GONE case.
     *
     * @param targetDir   the directory the recorder intends to use
     * @param reserveBytes minimum free bytes a new segment needs
     * @return the directory to actually write into — {@code targetDir} or an
     *         internal recordings dir
     */
    public File resolveTargetWithEnospcFallback(File targetDir, long reserveBytes) {
        return resolveTargetWithEnospcFallback(targetDir, reserveBytes, false);
    }

    /**
     * @param trackState when true, this resolution updates
     *        {@link #recordingsEnospcFallbackActive} so the UI banner /
     *        getActiveRecordingsStorageType() reflect a full-volume redirect.
     *        Only the PRIMARY recordings (cam_*) path passes true; secondary
     *        callers (OEM dvr_, smaller reserve) pass false so the two reserve
     *        thresholds can't flap the shared flag.
     */
    public File resolveTargetWithEnospcFallback(File targetDir, long reserveBytes, boolean trackState) {
        if (targetDir == null) return targetDir;
        try {
            String targetPath = targetDir.getAbsolutePath();
            // Already internal — nothing to fall back to. Don't touch the flag:
            // an internal-configured user is never "fell back from external."
            if (targetPath.startsWith(INTERNAL_BASE_DIR)) return targetDir;
            // A volume latched as refusing writes goes to internal whatever its free space.
            File faultSafe = writeFaultRedirect(targetDir, "recordings");
            if (faultSafe != targetDir) return faultSafe;

            // Measure free space on the target volume. A throw here means the
            // volume is unmounted/half-mounted (the GONE case) — not our job;
            // leave it to the unmount fallback path.
            long targetFree;
            try {
                File probe = RemovableStorageFs.exists(targetDir) ? targetDir : targetDir.getParentFile();
                if (probe == null || !RemovableStorageFs.exists(probe)) return targetDir;
                targetFree = RemovableStorageFs.statFsAvailableBytes(probe.getAbsolutePath());
            } catch (Throwable statThrow) {
                logWarn("ENOSPC-fallback: StatFs on external target " + targetPath
                    + " threw (" + statThrow.getMessage() + ") — treating as unmounted, "
                    + "leaving to the unmount fallback path");
                return targetDir;
            }

            if (targetFree >= reserveBytes) {
                // External volume has room for THIS segment — keep it. But only
                // CLEAR the full-fallback flag once free is durably above the
                // recovery hysteresis (200MB), not merely back over the per-segment
                // reserve (100MB). Setting the flag at <reserveBytes and clearing it
                // at >=reserveBytes shares one boundary, so a volume hovering at the
                // reserve flaps the banner / scope every segment rotation. The wider
                // clear threshold matches the periodic ticker (ENOSPC_FALLBACK_RECOVER_BYTES)
                // so both writers of the flag use the same hysteresis band.
                if (trackState && recordingsEnospcFallbackActive
                        && targetFree >= ENOSPC_FALLBACK_RECOVER_BYTES) {
                    recordingsEnospcFallbackActive = false;
                    // Idle gate: scoping moved back to the external pool. Mostly
                    // redundant (the session's final save hook bumps too) but
                    // covers a crash-between-clear-and-finalize losing the bump.
                    markStorageDirty();
                }
                return targetDir;
            }

            // External volume is mounted-but-full. Redirect to internal IFF
            // internal has the reserve.
            long internalFree = getInternalFreeSpace();
            if (internalFree < reserveBytes) {
                logWarn("ENOSPC-fallback: external target " + targetPath + " is full ("
                    + formatSize(targetFree) + " free < " + formatSize(reserveBytes)
                    + " reserve) AND internal is also short (" + formatSize(internalFree)
                    + " free) — cannot fall back; recording will fail to save");
                // Both volumes short — we did NOT redirect to internal, so don't
                // claim a fall-back. (The recording will likely fail; the wedge
                // detector + diagnostic log surface that separately.)
                if (trackState && recordingsEnospcFallbackActive) {
                    recordingsEnospcFallbackActive = false;
                    markStorageDirty();  // idle gate: measurement scope changed
                }
                return targetDir;
            }

            File internalDir = internalRecordingsDir;
            if (internalDir == null) return targetDir;
            if (!RemovableStorageFs.exists(internalDir)) RemovableStorageFs.mkdirs(internalDir);
            logWarn("ENOSPC-fallback: external target " + targetPath + " is full ("
                + formatSize(targetFree) + " free < " + formatSize(reserveBytes)
                + " reserve) — redirecting THIS segment to internal "
                + internalDir.getAbsolutePath() + " (" + formatSize(internalFree)
                + " free) so recording is not lost");
            // Rising edge of the fallback: trim internal to its effective cap NOW
            // (off this per-segment path, on the async executor) so internal stays
            // bounded from the first fallback segment rather than waiting up to 30s
            // for the periodic ticker. ensureRecordingsSpace's own active-volume
            // scoping does the internal-only bounding; it self-defers if the encoder
            // is mid-write. Only on the false→true transition so we don't re-enqueue
            // a reap every segment for the whole full-disk stint.
            //
            // ORDERING (data-loss guard): set the flag true BEFORE enqueueing so the
            // executor task observes it via the j.u.c. submit happens-before edge.
            // getActiveRecordingsStorageType() reads this flag to decide INTERNAL; if
            // the task ran while it still read false, ensureSpace would NOT rescope and
            // would reap the combined pool against the full external limit — deleting
            // the configured SD/USB archive. Setting it first makes the scoping engage.
            boolean risingEdge = trackState && !recordingsEnospcFallbackActive;
            if (trackState) recordingsEnospcFallbackActive = true;
            if (risingEdge) {
                markStorageDirty();  // idle gate: fallback re-scopes measurement to internal
                try {
                    asyncCleanupExecutor.execute(() -> {
                        try { ensureRecordingsSpace(0, internalDir); }
                        catch (Throwable t) { logWarn("Fallback-engage internal trim failed: " + t.getMessage()); }
                    });
                } catch (Throwable ignored) {
                    // Executor shutting down — the 30s ticker + post-save cleanup still bound internal.
                }
            }
            requestEarlyEmergencyReap();
            return internalDir;
        } catch (Throwable t) {
            logWarn("resolveTargetWithEnospcFallback failed, using target as-is: " + t.getMessage());
            return targetDir;
        }
    }

    /**
     * SURVEILLANCE-bucket analogue of {@link #resolveTargetWithEnospcFallback}:
     * when the configured external surveillance volume is mounted-but-FULL,
     * redirect THIS event clip to the INTERNAL SURVEILLANCE dir (not the
     * recordings internal dir) so it isn't quarantined as {@code .broken} on a
     * packed card.
     *
     * <p><b>Why a separate method.</b> {@link #resolveTargetWithEnospcFallback}
     * hard-codes {@code internalRecordingsDir} as its spill target and flips the
     * recordings UI banner. Spilling an {@code event_*.mp4} into the recordings
     * folder would orphan it: the surveillance cleanup scans
     * {@code getReapableDirs("surveillance")} with the {@code event_} prefix and
     * the recordings cleanup scans with the {@code cam} prefix — a surveillance
     * clip in the recordings dir matches neither and would never be reaped.
     * Spilling to {@code internalSurveillanceDir} (which IS in
     * {@code getAllSurveillanceDirs()}) keeps it in the surveillance reap pool.
     *
     * <p>Mirrors the conservative contract of the recordings variant: returns
     * {@code targetDir} unchanged when target is null, already internal, StatFs
     * throws (the unmounted/GONE case — left to the watchdog), the external has
     * room, or internal itself lacks the reserve. Does NOT touch the recordings
     * ENOSPC banner flag. Any throw returns {@code targetDir} as-is.
     *
     * <p>Resolved ONCE per trigger (callers guard {@code recording==false}), so
     * no clip is split across volumes.
     */
    public File resolveSurveillanceTargetWithEnospcFallback(File targetDir, long reserveBytes) {
        if (targetDir == null) return targetDir;
        try {
            String targetPath = targetDir.getAbsolutePath();
            if (targetPath.startsWith(INTERNAL_BASE_DIR)) return targetDir;
            File faultSafe = writeFaultRedirect(targetDir, "surveillance");
            if (faultSafe != targetDir) return faultSafe;

            long targetFree;
            try {
                File probe = RemovableStorageFs.exists(targetDir) ? targetDir : targetDir.getParentFile();
                if (probe == null || !RemovableStorageFs.exists(probe)) return targetDir;
                targetFree = RemovableStorageFs.statFsAvailableBytes(probe.getAbsolutePath());
            } catch (Throwable statThrow) {
                logWarn("ENOSPC-fallback(surveillance): StatFs on external target " + targetPath
                    + " threw (" + statThrow.getMessage() + ") — treating as unmounted, "
                    + "leaving to the unmount fallback path");
                return targetDir;
            }

            if (targetFree >= reserveBytes) {
                surveillanceEnospcRedirected = false;
                return targetDir;  // external has room for THIS clip
            }

            File internalDir = internalSurveillanceDir;
            if (internalDir == null) return targetDir;
            long internalFree = getInternalFreeSpace();
            if (internalFree < reserveBytes) {
                logWarn("ENOSPC-fallback(surveillance): external target " + targetPath + " is full ("
                    + formatSize(targetFree) + " free < " + formatSize(reserveBytes)
                    + " reserve) AND internal is also short (" + formatSize(internalFree)
                    + " free) — cannot fall back; event may fail to save");
                surveillanceEnospcRedirected = false;
                return targetDir;
            }

            if (!RemovableStorageFs.exists(internalDir)) RemovableStorageFs.mkdirs(internalDir);
            logWarn("ENOSPC-fallback(surveillance): external target " + targetPath + " is full ("
                + formatSize(targetFree) + " free < " + formatSize(reserveBytes)
                + " reserve) — redirecting THIS event to internal surveillance "
                + internalDir.getAbsolutePath() + " (" + formatSize(internalFree)
                + " free) so the event is not lost");
            surveillanceEnospcRedirected = true;
            requestEarlyEmergencyReap();
            return internalDir;
        } catch (Throwable t) {
            logWarn("resolveSurveillanceTargetWithEnospcFallback failed, using target as-is: " + t.getMessage());
            return targetDir;
        }
    }

    // ==================== Removable-volume write fault ====================

    /** Where finished trip files are written: the trips dir, or internal while its volume refuses writes. */
    public File getTripsWriteDir() {
        File dir = tripsDir;
        try {
            return writeFaultRedirect(dir, "trips");
        } catch (Throwable t) {
            return dir;
        }
    }

    /**
     * A writer could not open or write a file in {@code dir}. Runs a bounded write test
     * there; if dir's mounted SD/USB volume refuses it, latches that volume so every
     * category on it writes to internal. Returns true while the volume is latched.
     */
    public boolean reportWriteFault(File dir) {
        return reportWriteFault(dir, true);
    }

    /** {@code slowIsFault} false: a test that got no answer in time latches nothing, only a refused write does. */
    private boolean reportWriteFault(File dir, boolean slowIsFault) {
        StorageType type = externalVolumeOf(dir);
        if (type == null) return false;
        if (isWriteFaulted(type)) return true;
        boolean sd = type == StorageType.SD_CARD;
        String volume = sd ? sdCardPath : usbPath;
        // Unmounted or removed is the GONE case, owned by the mount fallback.
        if (!(sd ? sdCardAvailable : usbAvailable) || volume == null
                || !isPathLikelyMounted(volume)) {
            return false;
        }
        String[] why = new String[1];
        int result = writeTest(type, dir, why);
        if (result == WRITE_TEST_UNKNOWN) return false;  // caller cancelled / no thread
        if (result == WRITE_TEST_FULL) {
            logInfo("Write test failed in " + dir + writeTestReason(why[0])
                + " on a nearly full card — treated as full, not faulty (the ENOSPC fallback handles it)");
            return false;
        }
        boolean passed = result == WRITE_TEST_PASS;
        if (!passed && !slowIsFault && WRITE_TEST_NO_ANSWER.equals(why[0])) {
            logInfo("Write test in " + dir + " got " + why[0] + " — a slow card is not treated as faulty here");
            return false;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        int i = sd ? 0 : 1;
        boolean runStarted = false;
        boolean flapping = false;
        long delayMs = 0;
        WriteFault latched = null;
        synchronized (writeFaultLock) {
            if (isWriteFaulted(type)) return true;
            if (passed) {
                writeFailFirstMs[i] = 0;
                return false;
            }
            if (writeFailFirstMs[i] == 0 || now - writeFailLastMs[i] > WRITE_FAULT_RUN_GAP_MS) {
                writeFailFirstMs[i] = now;
                runStarted = true;
            }
            writeFailLastMs[i] = now;
            long onlineAt = sd ? sdOnlineAtMs : usbOnlineAtMs;
            boolean settling = onlineAt > 0 && now - onlineAt < WRITE_FAULT_MOUNT_SETTLE_MS;
            if (!settling || now - writeFailFirstMs[i] >= WRITE_FAULT_SETTLE_PERSIST_MS) {
                flapping = writeFaultClearedAtMs[i] > 0
                        && now - writeFaultClearedAtMs[i] < WRITE_FAULT_FLAP_WINDOW_MS;
                delayMs = flapping
                        ? Math.min(writeFaultClearedDelayMs[i] * 2, WRITE_FAULT_RETEST_MAX_MS)
                        : WRITE_FAULT_RETEST_MIN_MS;
                latched = new WriteFault(volume, dir, now, delayMs, flapping);
                latched.reason = why[0];
                if (sd) sdWriteFault = latched; else usbWriteFault = latched;
                writeFailFirstMs[i] = 0;
            }
        }
        String card = sd ? "SD card" : "USB drive";
        if (latched == null) {
            if (runStarted) {
                logInfo("Write test failed in " + dir + writeTestReason(why[0]) + " shortly after the "
                    + card + " mounted — treating it as faulty only if this persists");
            }
            return false;
        }
        logWarn(card + " refuses writes (write test failed in " + dir + writeTestReason(why[0])
            + ") — everything"
            + " stored on it now goes to internal storage until a re-test passes"
            + (flapping ? " (failed again soon after recovering; re-test in "
                + delayMs / 60_000 + " min)" : ""));
        captureWriteFaultDiagnosticsAsync(type, volume);
        markStorageDirty();  // idle gate: the pools on that volume rescope to internal
        // Failing again right after a passing re-test: the card is flaky — alert now.
        if (flapping) notifyWriteFault(type, latched);
        return true;
    }

    private static final long REMOVED_VOLUME_POLL_MS = 500L;
    private static final long REMOVED_VOLUME_LOOKUP_MS = 5_000L;
    private static final long REMOVED_VOLUME_RELEASE_MS = 15_000L;

    /**
     * Watches the block devices of the mounted SD card and USB drive. vold signals whoever has a file open there about
     * three seconds after one is pulled out, sooner than failed writes or the 15 s watchdog show it.
     */
    private void startRemovedVolumeWatch() {
        Thread t = new Thread(() -> {
            String[] paths = new String[2];
            String[] devices = new String[2];
            long[] lookedAtMs = new long[2];
            while (true) {
                try {
                    Thread.sleep(REMOVED_VOLUME_POLL_MS);
                    for (int i = 0; i < 2; i++) {
                        StorageType type = i == 0 ? StorageType.SD_CARD : StorageType.USB;
                        String path = i == 0 ? sdCardPath : usbPath;
                        if (path == null) {
                            devices[i] = null;
                        } else if (devices[i] == null || !path.equals(paths[i])) {
                            long now = android.os.SystemClock.elapsedRealtime();
                            if (path.equals(paths[i]) && now - lookedAtMs[i] < REMOVED_VOLUME_LOOKUP_MS) continue;
                            lookedAtMs[i] = now;
                            devices[i] = RemovedVolume.deviceToWatch(RemovedVolume.readMounts(),
                                    new File(path).getName(), RemovedVolume::deviceExists);
                        } else if (!RemovedVolume.deviceExists(devices[i])) {
                            String gone = devices[i];
                            devices[i] = null;
                            // A volume mounted again since then has another device.
                            if (isStillMountedFrom(gone, path)) onVolumeRemoved(type, path, gone);
                        }
                        paths[i] = path;
                    }
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    logWarn("Removed-volume watch: " + e.getMessage());
                }
            }
        }, "RemovedVolumeWatch");
        t.setDaemon(true);
        t.start();
    }

    private static boolean isStillMountedFrom(String device, String path) {
        return device.equals(RemovedVolume.mountedDevice(RemovedVolume.readMounts(), new File(path).getName()));
    }

    /**
     * What is stored on the volume moves to internal storage. No file stays open on it while vold unmounts it, whether
     * OverDrive stores anything there or not.
     */
    private void onVolumeRemoved(StorageType type, String path, String device) throws Exception {
        long start = android.os.SystemClock.elapsedRealtime();
        logWarn((type == StorageType.SD_CARD ? "SD card" : "USB drive") + " was removed while mounted (" + path
            + ", device " + device + ")");
        if (isStoredOn(type, recordingsStorageType, surveillanceStorageType, tripsStorageType)) {
            latchRemovedVolume(type, path);
        }
        abortRecordingsOn(path);
        String uuid = new File(path).getName();
        // vold unmounts it within seconds; until then a file opened meanwhile is let go too.
        do {
            for (String file : RemovedVolume.letGoOwnFiles(uuid)) logInfo("Let go of " + file);
            Thread.sleep(REMOVED_VOLUME_POLL_MS / 2);
        } while (isStillMountedFrom(device, path)
                && android.os.SystemClock.elapsedRealtime() - start < REMOVED_VOLUME_RELEASE_MS);
        logInfo(path + (isStillMountedFrom(device, path) ? " is still mounted " : " was unmounted ")
            + (android.os.SystemClock.elapsedRealtime() - start) + " ms after its removal was seen");
    }

    /** Whether any category is set to {@code type}. */
    static boolean isStoredOn(StorageType type, StorageType... categories) {
        for (StorageType category : categories) {
            if (category == type) return true;
        }
        return false;
    }

    /** As a write fault: every category goes to internal, and the (re)mount hook re-tests the volume at once. */
    private void latchRemovedVolume(StorageType type, String path) {
        int i = type == StorageType.USB ? 1 : 0;
        boolean again;
        WriteFault f;
        synchronized (writeFaultLock) {
            if (isWriteFaulted(type)) return;
            long now = android.os.SystemClock.elapsedRealtime();
            again = writeFaultClearedAtMs[i] > 0 && now - writeFaultClearedAtMs[i] < WRITE_FAULT_FLAP_WINDOW_MS;
            File dir = i == 0 ? sdCardRecordingsDir : usbRecordingsDir;
            f = new WriteFault(path, dir != null ? dir : new File(path), now, WRITE_FAULT_RETEST_MIN_MS, again);
            f.reason = "storage removed";
            if (i == 0) sdWriteFault = f; else usbWriteFault = f;
        }
        markStorageDirty();
        if (again) notifyWriteFault(type, f);  // it keeps dropping out: tell the driver
    }

    private void abortRecordingsOn(String path) {
        try {
            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                    com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
            com.overdrive.app.surveillance.GpuMosaicRecorder rec = pipeline != null ? pipeline.getRecorder() : null;
            com.overdrive.app.surveillance.HardwareEventRecorderGpu enc = rec != null ? rec.getEncoder() : null;
            if (enc != null) enc.abortIfRecordingOn(path);
            com.overdrive.app.camera.OemDashcamPipeline oem =
                    com.overdrive.app.daemon.CameraDaemon.getOemDashcamPipeline();
            if (oem != null) oem.abortIfRecordingOn(path);
        } catch (Throwable t) {
            logWarn("Could not end the recording on " + path + ": " + t.getMessage());
        }
    }

    /** True while {@code type}'s volume is latched as refusing writes. */
    public boolean isWriteFaulted(StorageType type) {
        WriteFault f = writeFaultFor(type);
        if (f == null) return false;
        return f.volumePath.equals(type == StorageType.SD_CARD ? sdCardPath : usbPath);
    }

    private WriteFault writeFaultFor(StorageType type) {
        if (type == StorageType.SD_CARD) return sdWriteFault;
        if (type == StorageType.USB) return usbWriteFault;
        return null;
    }

    /** {@code dir}, or the same category's internal dir while dir's volume is latched. */
    private File writeFaultRedirect(File dir, String category) {
        if (dir == null || (sdWriteFault == null && usbWriteFault == null)) return dir;
        StorageType type = externalVolumeOf(dir);
        if (type == null || !isWriteFaulted(type)) return dir;
        File internal = internalDirForCategory(categoryOfDir(dir, category));
        if (internal == null) return dir;
        if (!RemovableStorageFs.exists(internal)) RemovableStorageFs.mkdirs(internal);
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - writeFaultRedirectLoggedAtMs >= 60_000L) {  // starts log their own targets
            writeFaultRedirectLoggedAtMs = now;
            logWarn("Write fault: " + dir + " refuses writes — using " + internal);
        }
        maybeRetestWriteFaults();
        return internal;
    }

    private StorageType externalVolumeOf(File dir) {
        if (dir == null) return null;
        String p = dir.getAbsolutePath();
        if (isUnderRoot(p, sdCardPath)) return StorageType.SD_CARD;
        if (isUnderRoot(p, usbPath)) return StorageType.USB;
        return null;
    }

    private static boolean isUnderRoot(String path, String root) {
        if (root == null || root.isEmpty()) return false;
        String r = root.endsWith("/") ? root.substring(0, root.length() - 1) : root;
        return path.equals(r) || path.startsWith(r + "/");
    }

    private String categoryOfDir(File dir, String fallback) {
        if (samePath(dir, sdCardProximityDir) || samePath(dir, usbProximityDir)) return "proximity";
        if (samePath(dir, sdCardSurveillanceDir) || samePath(dir, usbSurveillanceDir)) return "surveillance";
        if (samePath(dir, sdCardTripsDir) || samePath(dir, usbTripsDir)) return "trips";
        if (samePath(dir, sdCardRecordingsDir) || samePath(dir, usbRecordingsDir)) return "recordings";
        return fallback;
    }

    private static boolean samePath(File a, File b) {
        return a != null && b != null && a.getAbsolutePath().equals(b.getAbsolutePath());
    }

    // ==================== FAT32 folder-entry relief ====================

    // FAT32 caps a folder at 65,536 directory entries; a full folder refuses new names with
    // ENOSPC while the card still has space. Relief frees entries in that folder only, oldest
    // events first, until a few events' worth of entries is free there (a clip needs its
    // .tmp name and its final name at the same time, then its sidecars).
    //
    // Evictions that do not reach that headroom are bounded by an allowance: a folder that ran
    // out may spend a few, each saved clip earns one back, and an exhausted allowance refills
    // slowly. A pass that does reach headroom gets its spend refunded.
    private static final int FOLDER_RELIEF_ALLOWANCE = 4;
    private static final long FOLDER_RELIEF_REFILL_MS = 30 * 60_000L;
    private static final int FOLDER_RELIEF_MAX_REPROBES = 3;
    // Orphans deleted per hold of surveillanceCleanupLock, which the event-trigger path also takes.
    private static final int FOLDER_RELIEF_ORPHAN_BATCH = 8;
    private static final long FOLDER_RELIEF_MIN_AGE_MS = 10 * 60_000L;
    private static final long FOLDER_RELIEF_RETRY_GAP_MS = 60_000L;
    private static final long FOLDER_RELIEF_SKIP_LOG_GAP_MS = 10 * 60_000L;
    private static final long FOLDER_RELIEF_DIRECT_LIST_TIMEOUT_MS = 4_000L;
    // Relief lists on its own thread outside every lock, so the shell listing may outlast 4 s.
    private static final long FOLDER_RELIEF_LIST_TIMEOUT_MS = 20_000L;
    // After making room while callers wait, relief pauses so their retries land before it probes again.
    private static final long FOLDER_RELIEF_OFFER_HOLD_MS = 150L;
    // A rename retry (with its one-entry hop) starts only while this much of the caller's wait is left.
    private static final long FOLDER_RELIEF_RETRY_RESERVE_MS = 200L;
    // How often a waiting caller checks it still wants the retry.
    private static final long FOLDER_RELIEF_WANTED_POLL_MS = 100L;
    // Top-ups in a row that found room before a folder stops being watched (a later failure re-arms it).
    private static final int FOLDER_RELIEF_ROOMY_TOP_UPS = 20;
    // Lets a save's sidecars land before the top-up probes the folder.
    private static final long FOLDER_TOP_UP_DELAY_MS = 30_000L;
    private static final long FOLDER_TOP_UP_RETRY_MS = 10_000L;
    // A later save's sidecars and thumbs are still landing this long after it; its probes could take their room.
    private static final long FOLDER_TOP_UP_QUIET_MS = 10_000L;
    // Folders that ran out of entries, kept across restarts so saves into them keep topping up.
    private static final String FOLDER_RELIEF_STATE_FILE =
        com.overdrive.app.util.ScratchRoot.path("overdrive_fat_relief_folders");
    private static final Object FOLDER_RELIEF_STATE_LOCK = new Object();
    private static final int FAT_DIR_MAX_ENTRIES = 65_536;
    // Serializes the one-entry hops so two clips never pick the same 8.3 name.
    private static final Object SHORT_NAME_RENAME_LOCK = new Object();
    private static final long SHORT_HOP_RETRY_MS = 20L;
    private static final long FOLDER_ENOSPC_NOTE_TTL_MS = 60_000L;
    // A FAT long name takes ceil(len/13) + 1 entries: 39 chars = 4 (a clip .tmp), 52 = 5 (a per-actor thumb).
    private static final String FOLDER_PROBE_FIT = folderProbeName(0, 39);
    private static final int FOLDER_PROBE_ROOMY_LENGTH = 52;
    // Headroom for a few more events (clips, sidecars, per-actor thumbs): 60 entries.
    private static final int FOLDER_HEADROOM_NAMES = 12;

    /** One relief pass. A caller that joins it waits for room the pass makes after that. */
    private static final class ReliefPass {
        java.util.concurrent.FutureTask<Void> task;  // set before the pass is published
        // Guarded by this. A step is room the pass made; its end counts as a last one.
        private int steps;
        private int callers;   // callers waiting on this pass or retrying in its room
        private boolean done;

        /** Joins unless the pass has ended: the steps already seen, or -1. */
        synchronized int join() {
            if (done) return -1;
            callers++;
            return steps;
        }

        synchronized void leave() {
            callers--;
        }

        /** Relief thread: room was made. True when a caller may be retrying in it now. */
        synchronized boolean offer() {
            steps++;
            notifyAll();
            return callers > 0;
        }

        /** The pass is over: a last retry for its callers. True when a caller may be retrying now. */
        synchronized boolean finish() {
            done = true;
            steps++;
            notifyAll();
            return callers > 0;
        }

        /** Waits until {@code untilNs} for a step after {@code seen[0]}: 1 = a step, 0 = timed out, -1 = ended. */
        synchronized int awaitStep(int[] seen, long untilNs) throws InterruptedException {
            while (true) {
                if (steps != seen[0]) {
                    seen[0] = steps;
                    return 1;
                }
                if (done) return -1;
                long leftNs = untilNs - System.nanoTime();
                if (leftNs <= 0) return 0;
                TimeUnit.NANOSECONDS.timedWait(this, leftNs);
            }
        }
    }

    private final java.util.Map<String, Integer> folderReliefAllowance =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> folderReliefExhaustedAtMs =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> folderOrphanSweptAtMs =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> folderReliefGapUntilMs =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> folderEnospcNotedAtMs =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> folderReliefSkipLoggedAtMs =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, ReliefPass> folderReliefInFlight =
        new java.util.concurrent.ConcurrentHashMap<>();
    // Folders that ran out this session (path -> volume root); saves into them top up headroom.
    private final java.util.Map<String, String> folderReliefActive =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> folderTopUpPending =
        java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Map<String, Long> folderLastSaveAtMs =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> folderNotAtLimitUntilMs =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Integer> folderRoomyTopUps =
        new java.util.concurrent.ConcurrentHashMap<>();
    // Final paths of clips waiting under a one-entry name; their sidecars are not orphans.
    private final java.util.Set<String> parkedClips = java.util.concurrent.ConcurrentHashMap.newKeySet();
    // Hop leftovers with a shell `rm` in flight (guarded by SHORT_NAME_RENAME_LOCK): no hop reuses them yet.
    private final java.util.Map<String, Integer> hopRmPending = new java.util.HashMap<>();
    private volatile boolean folderReliefStateLoaded;
    private volatile boolean folderReliefStateUnreadable;  // then this process never rewrites the list
    private final Object folderProbeLock = new Object();
    // Own thread, default priority: callers wait a bounded time on it, and its `ls`/`rm`
    // children must not be throttled behind recording I/O.
    private final java.util.concurrent.ScheduledExecutorService folderReliefExecutor =
        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "FolderEntryRelief");
            t.setDaemon(true);
            return t;
        });

    private static String folderProbeName(int index, int length) {
        StringBuilder sb = new StringBuilder(".od_entry_probe_").append(index).append('_');
        while (sb.length() < length) sb.append('x');
        return sb.toString();
    }

    /** A writer's create in {@code dir} failed with ENOSPC. */
    public void noteFolderEnospc(File dir) {
        java.util.Map<String, Long> notes = folderEnospcNotedAtMs;
        if (dir != null && notes != null) {
            notes.put(dir.getAbsolutePath(), android.os.SystemClock.elapsedRealtime());
        }
    }

    /**
     * A create/rename in {@code dir} failed; {@code knownFailure}: the caller saw it, otherwise
     * only acted on after {@link #noteFolderEnospc}. If dir is the external surveillance folder on
     * a FAT32 card that still has space but takes no new long name, frees entries there on the
     * relief thread. Never waits.
     */
    public void relieveFolderEntries(File dir, boolean knownFailure) {
        try {
            submitFolderRelief(dir, knownFailure, false, null);
        } catch (Throwable t) {
            // Best effort.
        }
    }

    /**
     * The rename of a clip's .tmp to {@code to} failed with {@code errno}; only ENOSPC is acted on.
     * In a full FAT32 surveillance folder the clip hops through a one-entry 8.3 name, so its final
     * name can take the entries its .tmp name gave back. Relief runs either way, and the rename is
     * retried each time it makes room (and once when it ends) while {@code retryWanted} holds and
     * {@code maxWaitMs} lasts. Returns 0 or the last errno.
     */
    public int renameInFullFolder(File from, File to, int errno, long maxWaitMs,
                                  java.util.function.BooleanSupplier retryWanted) {
        final long startNs = System.nanoTime();
        final int[] last = {errno};
        final File[] at = {from};  // the clip: its .tmp, or the one-entry name a failed move back left it at
        try {
            if (errno != android.system.OsConstants.ENOSPC) return errno;
            final File dir = to.getParentFile();
            // The hop belongs to this first attempt; its pauses only while the caller can still wait.
            final boolean canWait = maxWaitMs > 0 && retryWanted.getAsBoolean();
            last[0] = renameThroughShortName(at, to, errno, canWait ? retryWanted : () -> false);
            if (last[0] == 0 || !canWait) {
                relieveFolderEntries(dir, true);  // its sidecars and the next clip need room too
            } else {
                final long endNs = startNs + TimeUnit.MILLISECONDS.toNanos(maxWaitMs);
                final long cutoffNs = endNs - TimeUnit.MILLISECONDS.toNanos(FOLDER_RELIEF_RETRY_RESERVE_MS);
                // No retry could start any more: relief only, without waiting or skipping the retry gap.
                final boolean waits = retryWanted.getAsBoolean() && System.nanoTime() - cutoffNs < 0;
                awaitFolderRelief(dir, waits, cutoffNs, retryWanted, () -> {
                    if (!retryWanted.getAsBoolean()) return true;  // stop waiting
                    last[0] = at[0] != from ? moveParkedClip(at, to, to)
                        : renameThroughShortName(at, to, renameErrno(from, to), retryWanted);
                    return last[0] == 0 || !retryWanted.getAsBoolean();
                });
            }
            // Given up while parked: land if a save is still wanted (moving back takes as much room),
            // else back to its .tmp, where the caller's failure path deletes it as before.
            if (last[0] != 0 && at[0] != from) {
                int landing = retryWanted.getAsBoolean() ? moveParkedClip(at, to, to) : -1;
                if (landing == 0) {
                    last[0] = 0;
                } else {
                    if (landing != -1) last[0] = landing;
                    if (moveParkedClip(at, from, to) != 0) {
                        logWarn("Folder-entry relief: " + at[0] + " stays until the orphan sweep removes it");
                    }
                }
            }
        } catch (Throwable t) {
            // Best effort: the caller keeps the last rename result.
        } finally {
            if (isShortHopName(at[0].getName())) {
                // Stranded: it keeps that name, so no hop can reuse it while the sweeps wait it out.
                parkedClips.remove(to.getAbsolutePath());
                parkedClips.remove(parkedKey(at[0]));
            }
        }
        return last[0];
    }

    /** Moves a parked clip off its one-entry name and unmarks it in one step under the hop lock. */
    private int moveParkedClip(File[] at, File target, File to) {
        synchronized (SHORT_NAME_RENAME_LOCK) {
            int errno = renameErrno(at[0], target);
            if (errno == 0) {
                parkedClips.remove(parkedKey(at[0]));
                parkedClips.remove(to.getAbsolutePath());
                at[0] = target;
            }
            return errno;
        }
    }

    /**
     * Deletes a leftover one-entry hop file after re-checking, under the hop lock, that no clip
     * parked there meanwhile; its name stays reserved from hops until a shell `rm` fallback is done.
     */
    private boolean deleteHopLeftover(File f, long newestAllowedMs) {
        final String key = parkedKey(f);
        synchronized (SHORT_NAME_RENAME_LOCK) {
            if (isParkedClip(f) || !RemovableStorageFs.isFile(f) || RemovableStorageFs.lastModified(f) > newestAllowedMs) return false;
            if (RemovableStorageFs.delete(f)) return true;
            if (!RemovableStorageFs.exists(f)) return false;
            hopRmPending.merge(key, 1, Integer::sum);
        }
        try {
            rmForRelief(java.util.Collections.singletonList(f.getAbsolutePath()));
            return !RemovableStorageFs.exists(f);
        } finally {
            synchronized (SHORT_NAME_RENAME_LOCK) {
                hopRmPending.computeIfPresent(key, (k, n) -> n > 1 ? n - 1 : null);
            }
        }
    }

    /** A one-entry name the folder-entry relief uses briefly in a surveillance folder; its own sweeps own it. */
    public boolean isFolderReliefHopFile(File f) {
        return f != null && isShortHopName(f.getName())
            && "surveillance".equals(categoryOfDir(f.getParentFile(), null));
    }

    /**
     * 0 if the hop through a one-entry name landed; otherwise the last errno, with {@code at[0]}
     * the clip's name now. Its short retries stop once {@code retryWanted} turns false.
     */
    private int renameThroughShortName(File[] at, File to, int errno,
                                       java.util.function.BooleanSupplier retryWanted) {
        final File from = at[0];
        if (errno != android.system.OsConstants.ENOSPC || isShortHopName(from.getName())) return errno;
        final File dir = to.getParentFile();
        if (dir == null || !dir.equals(from.getParentFile())
                || !"surveillance".equals(categoryOfDir(dir, null))) {
            return errno;
        }
        String root = externalRootOf(dir);
        if (root == null || !"vfat".equals(volumeFsType(root))) return errno;
        final String[] note = new String[1];  // logged after the lock: the logger flushes a file
        try {
            return hopLocked(at, to, errno, retryWanted, note);
        } finally {
            if (note[0] != null) logInfo(note[0]);
        }
    }

    private int hopLocked(File[] at, File to, int errno, java.util.function.BooleanSupplier retryWanted,
                          String[] note) {
        final File from = at[0];
        final File dir = to.getParentFile();
        synchronized (SHORT_NAME_RENAME_LOCK) {
            File hop = null;
            int seed = from.getName().hashCode();
            for (int i = 0; i < 8 && hop == null; i++) {
                File candidate = new File(dir, shortHopName(seed + i));
                if (!hopRmPending.containsKey(parkedKey(candidate)) && nameIsFree(candidate)) {
                    hop = candidate;  // FAT lookups also match 8.3 aliases
                }
            }
            if (hop == null) return errno;
            // Marked before the clip moves there, so no sweep ever sees an unmarked hop file.
            final String hopKey = parkedKey(hop);
            parkedClips.add(hopKey);
            if (renameErrno(from, hop) != 0) {
                parkedClips.remove(hopKey);
                return errno;
            }
            // From here at[0] always names where the clip is, and its sidecars stay protected.
            at[0] = hop;
            parkedClips.add(to.getAbsolutePath());
            // A probe or another writer can hold the entries the .tmp gave back for a moment.
            int landed;
            for (int i = 0; ; i++) {
                landed = renameErrno(hop, to);
                if (landed == 0) {
                    parkedClips.remove(hopKey);
                    parkedClips.remove(to.getAbsolutePath());
                    at[0] = to;
                    note[0] = "Saved " + to.getName() + " through a one-entry name: its FAT32 folder is out of entries";
                    return 0;
                }
                if (landed != android.system.OsConstants.ENOSPC || i == 2 || !retryWanted.getAsBoolean()) break;
                pauseMs(SHORT_HOP_RETRY_MS);
                if (!retryWanted.getAsBoolean()) break;  // wanted no longer: don't land late
            }
            for (int i = 0; i < 3; i++) {
                if (renameErrno(hop, from) == 0) {  // back as it was
                    parkedClips.remove(hopKey);
                    parkedClips.remove(to.getAbsolutePath());
                    at[0] = from;
                    return landed;
                }
                if (i == 2 || !retryWanted.getAsBoolean()) break;
                pauseMs(SHORT_HOP_RETRY_MS);
            }
            // Parked: both names stay marked; later retries rename it from here.
            note[0] = "Folder-entry relief: " + to.getName() + " waits as " + hop.getName() + " for room";
            return landed;
        }
    }

    /** True only when the name is confirmed absent: a failed lookup must not let a rename replace a file. */
    private static boolean nameIsFree(File f) {
        try {
            android.system.Os.lstat(f.getAbsolutePath());
            return false;
        } catch (android.system.ErrnoException e) {
            return e.errno == android.system.OsConstants.ENOENT;
        }
    }

    private static void pauseMs(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // Capitals and 8.3 only, so FAT stores it in one entry with no long-name entries.
    private static String shortHopName(int seed) {
        return String.format(java.util.Locale.US, "OD%06X.TMP", seed & 0xFFFFFF);
    }

    private static boolean isShortHopName(String name) {
        // Case-blind: a FAT mount may list 8.3 names in lower case.
        if (name.length() != 12 || !name.regionMatches(true, 0, "OD", 0, 2)
                || !name.regionMatches(true, 8, ".TMP", 0, 4)) {
            return false;
        }
        for (int i = 2; i < 8; i++) {
            if (Character.digit(name.charAt(i), 16) < 0) return false;
        }
        return true;
    }

    private static int renameErrno(File from, File to) {
        boolean routedFrom = RemovableStorageFs.isRouted(from);
        if (routedFrom || RemovableStorageFs.isRouted(to)) {
            if (routedFrom != RemovableStorageFs.isRouted(to)) return android.system.OsConstants.EXDEV;
            if (RemovableStorageFs.renameTo(from, to)) return 0;
            return RemovableStorageFs.exists(from)
                    ? android.system.OsConstants.EIO : android.system.OsConstants.ENOENT;
        }
        try {
            android.system.Os.rename(from.getAbsolutePath(), to.getAbsolutePath());
            return 0;
        } catch (android.system.ErrnoException e) {
            return e.errno;
        }
    }

    /**
     * Joins relief for a failure the caller saw (if {@code waits}) and runs {@code retry} after each
     * step until it returns true or {@code stillWanted} turns false; no retry starts after
     * {@code cutoffNs} (System.nanoTime).
     */
    private boolean awaitFolderRelief(File dir, boolean waits, long cutoffNs,
                                      java.util.function.BooleanSupplier stillWanted,
                                      java.util.function.BooleanSupplier retry) {
        ReliefPass pass = null;
        try {
            int[] seen = {0};
            pass = submitFolderRelief(dir, true, waits, seen);
            if (pass == null || !waits) return false;
            final long pollNs = TimeUnit.MILLISECONDS.toNanos(FOLDER_RELIEF_WANTED_POLL_MS);
            while (stillWanted.getAsBoolean()) {  // checked outside the pass's monitor
                long nowNs = System.nanoTime();
                if (nowNs - cutoffNs >= 0) return false;
                int step = pass.awaitStep(seen, nowNs + Math.min(pollNs, cutoffNs - nowNs));
                if (step < 0) return false;
                if (step > 0 && System.nanoTime() - cutoffNs < 0 && retry.getAsBoolean()) return true;
            }
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Throwable t) {
            return false;
        } finally {
            if (pass != null && waits) pass.leave();
        }
    }

    /**
     * {@code urgent}: a caller waits on this failure (joined to the returned pass, steps it had
     * already seen in {@code seen[0]}), so the retry gap doesn't apply.
     */
    private ReliefPass submitFolderRelief(File dir, boolean knownFailure, boolean urgent, int[] seen) {
        if (dir == null || !"surveillance".equals(categoryOfDir(dir, null))) return null;
        final String path = dir.getAbsolutePath();
        final long now = android.os.SystemClock.elapsedRealtime();
        if (!knownFailure) {
            Long noted = folderEnospcNotedAtMs.get(path);
            if (noted == null || now - noted > FOLDER_ENOSPC_NOTE_TTL_MS) return null;
        }
        if (!urgent && untilMs(folderReliefGapUntilMs, path) > now) return null;
        final String root = externalRootOf(dir);
        if (root == null) return null;
        String fs = volumeFsType(root);
        if (!"vfat".equals(fs)) {
            logReliefSkip(path, "fs", root + " is " + (fs.isEmpty() ? "an unknown filesystem" : fs)
                + ", not FAT32 (vfat)");
            return null;
        }
        final ReliefPass fresh = new ReliefPass();
        fresh.task = new java.util.concurrent.FutureTask<>(() -> runFolderRelief(dir, root, false, fresh), null);
        for (int i = 0; i < 3; i++) {
            ReliefPass pass = registerRelief(path, fresh);
            if (pass == null) return null;
            if (pass == fresh) {
                if (urgent) seen[0] = fresh.join();  // 0: every step of a new pass is fresh
                try {
                    folderReliefExecutor.execute(() -> runRegisteredRelief(path, fresh));
                } catch (Throwable t) {
                    folderReliefInFlight.remove(path, fresh);
                    if (urgent) fresh.leave();
                    fresh.finish();
                    return null;
                }
                return fresh;
            }
            if (!urgent) return pass;  // a live pass covers this failure
            // Room the live pass made before this failure was not enough for it.
            int steps = pass.join();
            if (steps >= 0) {
                seen[0] = steps;
                return pass;
            }
        }
        return null;
    }

    /** Registers {@code pass} unless a live pass exists; returns the pass to wait on, or null. */
    private ReliefPass registerRelief(String path, ReliefPass pass) {
        for (int i = 0; i < 3; i++) {
            ReliefPass running = folderReliefInFlight.putIfAbsent(path, pass);
            if (running == null) return pass;
            if (!running.task.isDone()) return running;
            if (folderReliefInFlight.replace(path, running, pass)) return pass;
        }
        return null;
    }

    private void runRegisteredRelief(String path, ReliefPass pass) {
        try {
            pass.task.run();
        } finally {
            folderReliefInFlight.remove(path, pass);
            if (pass.finish()) holdForRetries();  // before the next pass probes this folder
        }
    }

    /** Offers new room to the pass's callers; while one may be retrying, waits before probing again. */
    private static void offerRoom(ReliefPass pass) {
        if (pass.offer()) holdForRetries();
    }

    private static void holdForRetries() {
        try {
            Thread.sleep(FOLDER_RELIEF_OFFER_HOLD_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A clip was saved: if its folder ran out of entries (now or before a restart), top up its headroom. */
    private void maybeTopUpFolder(File saved) {
        java.util.Map<String, String> active = folderReliefActive;
        if (active == null || saved == null) return;
        try {
            if (!folderReliefStateLoaded) loadFolderReliefState();
            if (active.isEmpty()) return;
            final File dir = saved.getParentFile();
            if (dir == null) return;
            final String path = dir.getAbsolutePath();
            final String root = active.get(path);
            if (root == null) return;
            folderLastSaveAtMs.put(path, android.os.SystemClock.elapsedRealtime());
            refundReliefAllowance(path, 1);  // one in, one out
            if (folderTopUpPending.add(path)) scheduleTopUp(dir, path, root, FOLDER_TOP_UP_DELAY_MS, false);
        } catch (Throwable t) {
            // Never in the way of onFileSaved.
        }
    }

    private void scheduleTopUp(File dir, String path, String root, long delayMs, boolean quietWaited) {
        try {
            folderReliefExecutor.schedule(() -> runTopUp(dir, path, root, quietWaited),
                delayMs, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            folderTopUpPending.remove(path);
        }
    }

    private void runTopUp(File dir, String path, String root, boolean quietWaited) {
        folderTopUpPending.remove(path);  // a save from here on schedules its own top-up
        final long now = android.os.SystemClock.elapsedRealtime();
        Long gapUntil = folderReliefGapUntilMs.get(path);
        long waitMs = gapUntil != null && gapUntil > now ? gapUntil - now + FOLDER_TOP_UP_RETRY_MS : 0L;
        Long lastSave = folderLastSaveAtMs.get(path);
        if (!quietWaited && lastSave != null) {
            waitMs = Math.max(waitMs, lastSave + FOLDER_TOP_UP_QUIET_MS - now);  // once per top-up
        }
        if (waitMs > 0) {
            if (folderTopUpPending.add(path)) scheduleTopUp(dir, path, root, waitMs, true);
            return;
        }
        final ReliefPass topUp = new ReliefPass();
        topUp.task = new java.util.concurrent.FutureTask<>(() -> runFolderRelief(dir, root, true, topUp), null);
        if (registerRelief(path, topUp) != topUp) {
            // Another pass is queued; top up after it.
            if (folderTopUpPending.add(path)) scheduleTopUp(dir, path, root, FOLDER_TOP_UP_RETRY_MS, true);
            return;
        }
        runRegisteredRelief(path, topUp);
    }

    /** Once per process: folders that ran out before a restart (path TAB volume root per line). */
    private void loadFolderReliefState() {
        synchronized (FOLDER_RELIEF_STATE_LOCK) {
            if (folderReliefStateLoaded) return;
            File f = new File(FOLDER_RELIEF_STATE_FILE);
            if (RemovableStorageFs.isFile(f)) {
                try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        int tab = line.indexOf('\t');
                        if (tab <= 0 || tab >= line.length() - 1) continue;
                        String path = line.substring(0, tab);
                        if (folderReliefActive.putIfAbsent(path, line.substring(tab + 1)) == null) {
                            // One removal until saves earn more: a reboot must not re-grant a spent allowance.
                            folderReliefAllowance.putIfAbsent(path, 1);
                        }
                    }
                } catch (java.io.FileNotFoundException e) {
                    if (RemovableStorageFs.exists(f)) folderReliefStateUnreadable = true;  // else removed meanwhile
                } catch (Exception e) {
                    folderReliefStateUnreadable = true;
                    logDebug("Folder-entry relief state unreadable: " + e.getMessage());
                }
            }
            folderReliefStateLoaded = true;  // last: readers that skip the lock must see the whole list
        }
    }

    private void saveFolderReliefState() {
        synchronized (FOLDER_RELIEF_STATE_LOCK) {
            if (folderReliefStateUnreadable) return;
            StringBuilder sb = new StringBuilder();
            for (java.util.Map.Entry<String, String> e : folderReliefActive.entrySet()) {
                sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
            }
            File f = new File(FOLDER_RELIEF_STATE_FILE);
            if (sb.length() == 0) {
                if (RemovableStorageFs.exists(f) && !RemovableStorageFs.delete(f)) logDebug("Folder-entry relief state not removed");
                return;
            }
            File tmp = new File(FOLDER_RELIEF_STATE_FILE + ".tmp");
            try (java.io.FileOutputStream out = RemovableStorageFs.openOutput(tmp, false)) {
                out.write(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.getFD().sync();  // a power cut right after the rename must not leave it empty
            } catch (Exception e) {
                logDebug("Folder-entry relief state not saved: " + e.getMessage());
                return;
            }
            if (!RemovableStorageFs.renameTo(tmp, f)) {
                logDebug("Folder-entry relief state not saved: rename failed");
                RemovableStorageFs.delete(tmp);
            }
        }
    }

    private static long untilMs(java.util.Map<String, Long> map, String path) {
        Long until = map.get(path);
        return until != null ? until : Long.MIN_VALUE;
    }

    private String externalRootOf(File dir) {
        StorageType type = externalVolumeOf(dir);
        if (type == StorageType.SD_CARD) return sdCardAvailable ? sdCardPath : null;
        if (type == StorageType.USB) return usbAvailable ? usbPath : null;
        return null;
    }

    private void logReliefSkip(String path, String reason, String detail) {
        String key = path + "|" + reason;
        long now = android.os.SystemClock.elapsedRealtime();
        Long last = folderReliefSkipLoggedAtMs.get(key);
        if (last != null && now - last < FOLDER_RELIEF_SKIP_LOG_GAP_MS) return;
        folderReliefSkipLoggedAtMs.put(key, now);
        logWarn("Folder-entry relief skipped for " + path + ": " + detail);
    }

    private void refundReliefAllowance(String path, int count) {
        if (count <= 0 || !folderReliefAllowance.containsKey(path)) return;
        folderReliefAllowance.merge(path, count, (a, b) -> Math.min(FOLDER_RELIEF_ALLOWANCE, a + b));
        folderReliefExhaustedAtMs.remove(path);
    }

    /** True when an eviction may run; a used-up allowance earns one back a refill period later. */
    private boolean hasReliefAllowance(String path) {
        Integer allowance = folderReliefAllowance.get(path);
        if (allowance == null) return false;
        if (allowance > 0) return true;
        long now = android.os.SystemClock.elapsedRealtime();
        Long exhaustedAt = folderReliefExhaustedAtMs.putIfAbsent(path, now);
        Integer recheck = folderReliefAllowance.get(path);
        if (recheck != null && recheck > 0) {  // a save refunded one meanwhile: nothing to time
            if (exhaustedAt == null) folderReliefExhaustedAtMs.remove(path, now);
            return true;
        }
        if (exhaustedAt == null || now - exhaustedAt < FOLDER_RELIEF_REFILL_MS) return false;
        refundReliefAllowance(path, 1);
        return true;
    }

    private boolean takeReliefAllowance(String path) {
        boolean[] taken = {false};
        folderReliefAllowance.computeIfPresent(path, (k, v) -> {
            if (v <= 0) return v;
            taken[0] = true;
            return v - 1;
        });
        return taken[0];
    }

    private void runFolderRelief(File dir, String root, boolean topUp, ReliefPass pass) {
        final String path = dir.getAbsolutePath();
        try {
            if (!folderReliefStateLoaded) loadFolderReliefState();
            if (topUp && !folderReliefActive.containsKey(path)) return;
            // Card not mounted right now (e.g. shutting down): keep watching its folder.
            String mountedRoot = externalRootOf(dir);
            if (mountedRoot == null) return;
            // Re-checked on the relief thread: storage settings or the mounted card may have changed
            // (or are still being restored after a remount). Skip this pass; the folder stays watched.
            if (!"surveillance".equals(categoryOfDir(dir, null)) || !root.equals(mountedRoot)) return;
            String fs = volumeFsType(root);
            if (!"vfat".equals(fs)) {
                // "" = /proc/mounts unreadable now
                if (!fs.isEmpty() && folderReliefActive.remove(path) != null) saveFolderReliefState();
                logReliefSkip(path, "fs", root + " is " + (fs.isEmpty() ? "an unknown filesystem" : fs)
                    + ", not FAT32 (vfat)");
                return;
            }
            int[] fit = new int[1];
            int state = probeHeadroom(dir, fit);
            if (fit[0] == 0) offerRoom(pass);  // only now: the probes could have taken that room
            if (state == 0) {
                if (topUp) noteRoomyTopUp(path);
                return;
            }
            folderRoomyTopUps.remove(path);
            final long now = android.os.SystemClock.elapsedRealtime();
            // Non-waiting callers (rotation, continuous start, top-ups) don't try again for a minute.
            final long gapUntil = now + FOLDER_RELIEF_RETRY_GAP_MS;
            if (state != android.system.OsConstants.ENOSPC) {
                folderReliefGapUntilMs.put(path, gapUntil);
                logReliefSkip(path, "probe", state == android.system.OsConstants.EEXIST
                    ? "a probe file could not be removed"
                    : "probe failed (" + android.system.OsConstants.errnoName(state) + "), not a full folder");
                return;
            }
            long free = RemovableStorageFs.statFsAvailableBytes(path);
            // Bytes short: the card is full, which the ENOSPC fallback and the reaper own.
            if (free < WRITE_FAULT_MIN_FREE_BYTES) {
                folderReliefGapUntilMs.put(path, gapUntil);
                return;
            }
            if (untilMs(folderNotAtLimitUntilMs, path) > now) return;  // logged when found
            // With nothing left to evict, list only when an orphan sweep is due.
            Long sweptAt = folderOrphanSweptAtMs.get(path);
            boolean sweepDue = sweptAt == null || now - sweptAt >= FOLDER_RELIEF_MIN_AGE_MS;
            if (!hasReliefAllowance(path) && !sweepDue) {
                folderReliefGapUntilMs.put(path, gapUntil);
                logReliefSkip(path, "allowance", "removal allowance used up; each saved clip earns one");
                return;
            }
            File[] files = listFolderForRelief(dir);
            if (files == null) {
                // Each attempt re-lists the whole folder.
                folderReliefGapUntilMs.put(path, gapUntil);
                logReliefSkip(path, "listing", "folder listing incomplete, retrying in 1 min");
                return;
            }
            // Far below 65,536 entries the refusal has another cause, and removing clips won't help.
            int used = fatEntriesInUse(files);
            if (used < FAT_DIR_MAX_ENTRIES / 2) {
                folderNotAtLimitUntilMs.put(path, now + FOLDER_RELIEF_MIN_AGE_MS);
                logReliefSkip(path, "entries", "only " + used + " of " + FAT_DIR_MAX_ENTRIES
                    + " folder entries in use, so this is not the FAT32 folder limit");
                return;
            }
            if (!root.equals(folderReliefActive.put(path, root))) {
                // An unreadable state list can't tell a new folder from one that ran out before.
                folderReliefAllowance.putIfAbsent(path, folderReliefStateUnreadable ? 1 : FOLDER_RELIEF_ALLOWANCE);
                saveFolderReliefState();
            }
            relieveFolder(dir, files, free, topUp, pass);
        } catch (Throwable t) {
            logWarn("Folder-entry relief failed in " + path + ": " + t.getMessage());
        }
    }

    /** A top-up found headroom without removing anything; after enough in a row the folder isn't watched. */
    private void noteRoomyTopUp(String path) {
        if (folderRoomyTopUps.merge(path, 1, Integer::sum) < FOLDER_RELIEF_ROOMY_TOP_UPS) return;
        folderRoomyTopUps.remove(path);
        if (folderReliefActive.remove(path) != null) {
            saveFolderReliefState();
            logInfo("Folder-entry relief: " + path + " has room again; top-ups stop until it runs out");
        }
    }

    /** Directory entries the names take on FAT32, counting "." and "..": ceil(len/13) + 1 each. */
    private static int fatEntriesInUse(File[] files) {
        long used = 2;
        for (File f : files) used += 1 + (f.getName().length() + 12) / 13;
        return (int) Math.min(Integer.MAX_VALUE, used);
    }

    /** Probes dir for headroom: 0, ENOSPC or another errno; {@code fit[0]} gets the .tmp-sized probe's result. */
    private int probeHeadroom(File dir, int[] fit) {
        final int enospc = android.system.OsConstants.ENOSPC;
        int goal = folderHeadroomErrno(dir);
        fit[0] = goal == 0 ? 0 : probeFolderEntry(dir, FOLDER_PROBE_FIT);
        if (goal == enospc && fit[0] != 0 && fit[0] != enospc) goal = fit[0];  // the probe itself failed
        if (fit[0] == android.system.OsConstants.EEXIST) goal = fit[0];  // a stuck probe file decides
        return goal;
    }

    /** Every name in dir, or null when the listing may be incomplete. */
    private File[] listFolderForRelief(File dir) {
        DirListing direct = listFilesDirectWithStatus(dir, null, FOLDER_RELIEF_DIRECT_LIST_TIMEOUT_MS);
        if (direct.complete) return direct.files;
        DirListing shell = listFilesViaShellChecked(dir, FOLDER_RELIEF_LIST_TIMEOUT_MS);
        return shell.complete ? shell.files : null;
    }

    private long statInvalidationSeqNow() {
        synchronized (categoryStatCacheLock) {
            return statInvalidationSeq;
        }
    }

    /**
     * Orphans first, then one oldest event per probe, until headroom exists. Java unlinks run under
     * surveillanceCleanupLock (orphans in batches, events one at a time); orphan checks, probes and
     * the shell `rm` fallback run outside it.
     */
    private void relieveFolder(File dir, File[] files, long freeBytes, boolean topUp, ReliefPass pass) {
        final String path = dir.getAbsolutePath();
        final long newestAllowedMs = System.currentTimeMillis() - FOLDER_RELIEF_MIN_AGE_MS;  // mtime clock
        final String prefix = namePrefixForCategory("surveillance");
        final String ext = primaryExtensionForCategory("surveillance");
        final String[] sidecarExts = sidecarExtensionsForCategory("surveillance");
        final String[] auxPrefixes = auxiliaryPrefixesForCategory("surveillance");
        final int enospc = android.system.OsConstants.ENOSPC;
        Set<String> names = new HashSet<>(files.length * 2);
        for (File f : files) names.add(f.getName());

        List<File> events = new ArrayList<>();
        List<File> orphanFiles = new ArrayList<>();
        List<String> orphanStems = new ArrayList<>();  // null: a stale clip partial, no clip to check
        for (File f : files) {
            String name = f.getName();
            if (name.startsWith(prefix) && name.endsWith(ext)) {
                events.add(f);
                continue;
            }
            if ((name.startsWith(prefix) && (name.endsWith(ext + ".tmp") || name.endsWith(ext + ".broken")))
                    || isShortHopName(name)) {
                orphanFiles.add(f);  // a clip partial; the age check keeps a live recording's .tmp
                orphanStems.add(null);
                continue;
            }
            String stem = sidecarOwnerStem(name, prefix, sidecarExts, auxPrefixes);
            if (stem == null || names.contains(stem + ext) || names.contains(stem + ext + ".tmp")) continue;
            orphanFiles.add(f);
            orphanStems.add(stem);
        }
        // event_<yyyyMMdd_HHmmss> names sort oldest-first without a stat per file.
        events.sort(Comparator.comparing(File::getName));
        // Kept as size rotation keeps them: SafeKeep locks, then fresh upload pins (empty when off).
        java.util.Set<String> safeKept;
        try {
            safeKept = com.overdrive.app.safekeep.SafeKeep.retainedAmong(events,
                scopedLimitBytesForCategory("surveillance"));
        } catch (Throwable t) {
            safeKept = null;  // unknown what SafeKeep keeps: remove orphans only
            logWarn("Folder-entry relief: SafeKeep state unavailable, no clips removed: " + t.getMessage());
        }
        final java.util.Map<String, List<File>> auxIndex = auxIndexOf(files, auxPrefixes);

        int orphans = 0;
        int nextOrphan = 0;
        while (nextOrphan < orphanFiles.size()) {
            List<File> doomed = new ArrayList<>();
            while (nextOrphan < orphanFiles.size() && doomed.size() < FOLDER_RELIEF_ORPHAN_BATCH) {
                File f = orphanFiles.get(nextOrphan);
                String stem = orphanStems.get(nextOrphan);
                nextOrphan++;
                if (RemovableStorageFs.lastModified(f) > newestAllowedMs || !RemovableStorageFs.isFile(f)) continue;
                // The listing can predate the clip's save, or miss names: confirm the clip is gone.
                if (stem != null ? clipOnDisk(dir, stem + ext) : isParkedClip(f)) continue;
                doomed.add(f);
            }
            if (doomed.isEmpty()) continue;
            int deleted = 0;
            List<String> stuck = new ArrayList<>();
            List<File> plain = new ArrayList<>(doomed.size());
            List<File> hops = new ArrayList<>();
            for (File f : doomed) (isShortHopName(f.getName()) ? hops : plain).add(f);
            synchronized (surveillanceCleanupLock) {
                deleted += unlinkForRelief(plain, stuck);
            }
            // Leftover hop files (not in any size count) wait for the hop lock without holding this one.
            for (File f : hops) {
                if (deleteHopLeftover(f, newestAllowedMs)) deleted++;
            }
            // The shell fallback can block for seconds; the event-trigger path takes that lock too.
            deleted += rmForRelief(stuck);
            orphans += deleted;
            if (deleted > 0) offerRoom(pass);
        }
        folderOrphanSweptAtMs.put(path, android.os.SystemClock.elapsedRealtime());

        long seqAtProbe = statInvalidationSeqNow();
        int[] fitOut = new int[1];
        int goal = probeHeadroom(dir, fitOut);
        int fit = fitOut[0];
        if (fit == 0) offerRoom(pass);
        int evicted = 0;
        int spent = 0;
        int next = 0;
        int reprobes = 0;
        boolean deleteFailed = false;
        boolean allowanceUsedUp = false;
        boolean bytesShort = false;
        while (goal == enospc && safeKept != null) {
            // Next eligible clip, checked outside the lock and again under it.
            File event = null;
            while (next < events.size()) {
                File candidate = events.get(next++);
                if (isReliefProtected(candidate, newestAllowedMs, safeKept)) continue;
                event = candidate;
                break;
            }
            if (event == null) break;
            if (freeBytesOrZero(path) < WRITE_FAULT_MIN_FREE_BYTES) {
                bytesShort = true;  // the card filled up meanwhile: not a folder-entry problem
                break;
            }
            if (!hasReliefAllowance(path) || !takeReliefAllowance(path)) {
                allowanceUsedUp = true;
                break;
            }
            boolean evictedOne = false;
            boolean otherCleanup = false;
            boolean skipped = false;
            final long size = RemovableStorageFs.length(event);
            List<String> stuck = null;
            synchronized (surveillanceCleanupLock) {
                // Another cleanup deleted since the probe: measure again before deleting more.
                if (statInvalidationSeqNow() != seqAtProbe) {
                    otherCleanup = true;
                } else if (isReliefProtected(event, newestAllowedMs, safeKept)) {
                    skipped = true;  // removed, written or locked while this pass waited for the lock
                } else {
                    stuck = new ArrayList<>(1);
                    unlinkForRelief(java.util.Collections.singletonList(event), stuck);
                }
            }
            if (stuck != null) {
                rmForRelief(stuck);  // outside the lock, as for orphans
                evictedOne = !RemovableStorageFs.exists(event);
            }
            if (evictedOne) {
                finishEviction(dir, event, size, ext, sidecarExts, auxIndex);
                evicted++;
                spent++;
            } else {
                refundReliefAllowance(path, 1);
                if (otherCleanup) {
                    next--;  // reconsider this clip after measuring again
                    if (++reprobes > FOLDER_RELIEF_MAX_REPROBES) break;
                } else if (!skipped) {
                    logWarn("Folder-entry relief: failed to delete " + event.getAbsolutePath());
                    deleteFailed = true;
                    break;
                }
            }
            seqAtProbe = statInvalidationSeqNow();
            goal = probeHeadroom(dir, fitOut);
            fit = fitOut[0];
            if (evictedOne || fit == 0) offerRoom(pass);
        }

        if (orphans > 0 || evicted > 0) {
            invalidateCategorySizeCache("surveillance");
            markStorageDirtyForPool("surveillance");
        }
        final boolean fits = fit == 0;
        String outcome;
        if (goal == 0) {
            refundReliefAllowance(path, spent);  // evictions that reached headroom were needed
            outcome = "";
        } else {
            // Non-waiting callers (rotation, continuous start, top-ups) don't re-list for a minute.
            folderReliefGapUntilMs.put(path,
                android.os.SystemClock.elapsedRealtime() + FOLDER_RELIEF_RETRY_GAP_MS);
            if (goal != enospc) {
                outcome = "; probe failed (" + android.system.OsConstants.errnoName(goal) + ")";
            } else if (safeKept == null) {
                outcome = "; SafeKeep state unavailable";
            } else if (allowanceUsedUp) {
                outcome = "; removal allowance used up (each saved clip earns one)";
            } else if (bytesShort) {
                outcome = "; the card ran out of space";
            } else if (deleteFailed) {
                outcome = "; a delete failed";
            } else if (next >= events.size()) {
                outcome = "; nothing older than 10 min left to remove";
            } else {
                outcome = "; measurements kept changing";
            }
            outcome += fits ? ", the next clip fits" : ", still full";
        }
        String msg = "Folder full: " + dir + " (vfat, " + formatSize(freeBytes) + " free)"
            + (topUp ? " top-up" : " refused a new file name") + " — removed " + orphans
            + " orphan file(s) and " + evicted + " oldest event(s)" + outcome;
        if (topUp && fits) {
            logInfo(msg);
        } else {
            logWarn(msg);
        }
    }

    /** Not evictable: gone, written in the last 10 minutes, SafeKeep-locked, or kept by SafeKeep. */
    private boolean isReliefProtected(File event, long newestAllowedMs, java.util.Set<String> safeKept) {
        return isSurveillanceRehomeGraceProtected(event)
            || !RemovableStorageFs.exists(event) || RemovableStorageFs.lastModified(event) > newestAllowedMs
            || com.overdrive.app.safekeep.SafeKeep.isLockedForEmergency(event)
            || safeKept.contains(event.getAbsolutePath());
    }

    private static long freeBytesOrZero(String path) {
        try {
            return RemovableStorageFs.statFsAvailableBytes(path);
        } catch (Throwable t) {
            return 0L;  // volume gone
        }
    }

    /** The evicted clip is gone: its sidecars, per-actor thumbs and index row go too (no lock needed). */
    private void finishEviction(File dir, File event, long size, String ext, String[] sidecarExts,
                                java.util.Map<String, List<File>> auxIndex) {
        String stem = stemForName(event.getName(), ext);
        List<File> doomed = new ArrayList<>();
        for (String sidecarExt : sidecarExts) doomed.add(new File(dir, stem + sidecarExt));
        List<File> aux = auxIndex.get(stem);
        if (aux != null) doomed.addAll(aux);
        try { com.overdrive.app.server.timeline.TimelineLedger.noteDeleting(event, "relief"); } catch (Throwable ignored) { }
        deleteAllForRelief(doomed);
        try {
            com.overdrive.app.server.RecordingsIndex.getInstance().removeByPath(event.getAbsolutePath());
        } catch (Throwable ignored) {}
        try {
            com.overdrive.app.server.RecordingsApiHandler.invalidateRecordingCache(event.getAbsolutePath());
        } catch (Throwable ignored) {}
        logInfo("Deleted old file: " + event.getAbsolutePath() + " (" + formatSize(size)
            + ") — FAT32 folder-entry relief [surveillance]");
    }

    /** A clip waiting under its one-entry name for room: never a leftover, however old it looks. */
    private boolean isParkedClip(File f) {
        java.util.Set<String> parked = parkedClips;
        return parked != null && parked.contains(parkedKey(f));
    }

    /** parkedClips key: hop names case-blind (a FAT mount may list them in lower case), others as is. */
    private static String parkedKey(File f) {
        String name = f.getName();
        if (!isShortHopName(name)) return f.getAbsolutePath();
        return new File(f.getParentFile(), name.toUpperCase(java.util.Locale.US)).getAbsolutePath();
    }

    /** The clip is on disk as its .tmp, under its final name, or waiting under a one-entry name. */
    private boolean clipOnDisk(File dir, String clipName) {
        File clip = new File(dir, clipName);
        synchronized (SHORT_NAME_RENAME_LOCK) {  // a hop in progress briefly hides both names
            // In the order a clip moves (parked, .tmp, final), so a rename landing between checks is seen.
            return parkedClips.contains(clip.getAbsolutePath())
                || RemovableStorageFs.exists(new File(dir, clipName + ".tmp")) || RemovableStorageFs.exists(clip);
        }
    }

    /** Java unlink, then one shell `rm -f` for whatever the FUSE mount refused. */
    private int deleteAllForRelief(List<File> files) {
        List<String> stuck = new ArrayList<>();
        int deleted = unlinkForRelief(files, stuck);
        return deleted + rmForRelief(stuck);
    }

    /** Java unlink only (quick enough to hold a lock for); paths it couldn't remove go to {@code stuck}. */
    private static int unlinkForRelief(List<File> files, List<String> stuck) {
        int deleted = 0;
        for (File f : files) {
            if (RemovableStorageFs.delete(f)) {
                deleted++;
            } else if (RemovableStorageFs.exists(f)) {
                stuck.add(f.getAbsolutePath());
            }
        }
        return deleted;
    }

    /** One bounded shell `rm -f` for {@code stuck}; how many of them are gone afterwards. */
    private int rmForRelief(List<String> stuck) {
        if (stuck.isEmpty()) return 0;
        int deleted = 0;
        // Routed volumes are only reachable through the app: delete there, not via shell rm.
        List<String> viaShell = new ArrayList<>(stuck.size());
        for (String path : stuck) {
            if (!RemovableStorageFs.isRouted(path)) viaShell.add(path);
            else if (RemovableStorageFs.delete(new File(path)) || !RemovableStorageFs.exists(new File(path))) deleted++;
        }
        if (viaShell.isEmpty()) return deleted;
        stuck = viaShell;
        List<String> cmd = new ArrayList<>(stuck.size() + 2);
        cmd.add("rm");
        cmd.add("-f");
        cmd.addAll(stuck);
        try {
            Process p = Runtime.getRuntime().exec(cmd.toArray(new String[0]));
            waitForBounded(p, 4_000, "folderRelief rm(" + stuck.size() + ")");
        } catch (Exception e) {
            logWarn("Folder-entry relief rm failed: " + e.getMessage());
        }
        for (String p : stuck) {
            if (!RemovableStorageFs.exists(new File(p))) deleted++;
        }
        return deleted;
    }

    /** Clip stem owning a surveillance sidecar or per-actor thumb (the orphan-pass parse), or null. */
    private static String sidecarOwnerStem(String name, String prefix, String[] sidecarExts,
                                           String[] auxPrefixes) {
        for (String aux : auxPrefixes) {
            if (name.startsWith(aux)) return auxOwnerStem(name, aux);
        }
        if (!name.startsWith(prefix)) return null;
        for (String ext : sidecarExts) {
            if (name.endsWith(ext)) return name.substring(0, name.length() - ext.length());
        }
        return null;
    }

    /** {@link #buildAuxiliaryIndex} from a listing the caller already holds. */
    private static java.util.Map<String, List<File>> auxIndexOf(File[] files, String[] auxPrefixes) {
        java.util.Map<String, List<File>> index = new java.util.HashMap<>();
        for (File f : files) {
            String name = f.getName();
            for (String aux : auxPrefixes) {
                if (!name.startsWith(aux)) continue;
                String owner = auxOwnerStem(name, aux);
                if (owner != null) index.computeIfAbsent(owner, k -> new ArrayList<>()).add(f);
                break;   // first matching aux prefix wins
            }
        }
        return index;
    }

    /** Creates then removes an empty file named {@code name} in dir: 0 on success, else the errno. */
    private int probeFolderEntry(File dir, String name) {
        synchronized (folderProbeLock) {  // leaf lock: probes reuse fixed names
            List<File> probe = java.util.Collections.singletonList(new File(dir, name));
            deleteAllForRelief(probe);
            int errno = 0;
            try {
                java.io.FileDescriptor fd = android.system.Os.open(probe.get(0).getAbsolutePath(),
                    android.system.OsConstants.O_CREAT | android.system.OsConstants.O_EXCL
                        | android.system.OsConstants.O_WRONLY, 0600);
                try {
                    android.system.Os.close(fd);
                } catch (android.system.ErrnoException e) {
                    errno = e.errno;
                }
            } catch (android.system.ErrnoException e) {
                return e.errno;
            }
            // A probe that stays would hold the very room it found.
            deleteAllForRelief(probe);
            return RemovableStorageFs.exists(probe.get(0)) ? android.system.OsConstants.EEXIST : errno;
        }
    }

    /** 0 when FOLDER_HEADROOM_NAMES 5-entry names fit at once, else the errno that stopped it. */
    private int folderHeadroomErrno(File dir) {
        synchronized (folderProbeLock) {
            List<File> probes = new ArrayList<>(FOLDER_HEADROOM_NAMES);
            for (int i = 1; i <= FOLDER_HEADROOM_NAMES; i++) {
                probes.add(new File(dir, folderProbeName(i, FOLDER_PROBE_ROOMY_LENGTH)));
            }
            // Earlier passes' leftovers, the .tmp-sized probe's too, hold the room being measured.
            List<File> leftovers = new ArrayList<>(probes);
            leftovers.add(new File(dir, FOLDER_PROBE_FIT));
            deleteAllForRelief(leftovers);
            for (File leftover : leftovers) {
                if (RemovableStorageFs.exists(leftover)) return android.system.OsConstants.EEXIST;
            }
            int made = 0;
            int errno = 0;
            try {
                for (File probe : probes) {
                    java.io.FileDescriptor fd = android.system.Os.open(probe.getAbsolutePath(),
                        android.system.OsConstants.O_CREAT | android.system.OsConstants.O_EXCL
                            | android.system.OsConstants.O_WRONLY, 0600);
                    made++;
                    android.system.Os.close(fd);
                }
            } catch (android.system.ErrnoException e) {
                errno = e.errno;
            }
            List<File> madeProbes = probes.subList(0, made);
            deleteAllForRelief(madeProbes);
            for (File probe : madeProbes) {
                if (RemovableStorageFs.exists(probe)) return android.system.OsConstants.EEXIST;
            }
            return errno;
        }
    }

    /** Filesystem backing an external volume root ("vfat", "exfat", ...) per /proc/mounts; "" if unknown. */
    private static String volumeFsType(String root) {
        String volumeName = new File(root).getName();
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/mounts"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.split("\\s+");
                if (parts.length < 3) continue;
                String fs = parts[2];
                // FUSE / sdcardfs / esdfs are views over the real mount.
                if (fs.startsWith("fuse") || "sdcardfs".equals(fs) || "esdfs".equals(fs)) continue;
                if (parts[1].equals(root)
                        || (!volumeName.isEmpty() && parts[1].endsWith("/" + volumeName))) {
                    return fs;
                }
            }
        } catch (Throwable ignored) {
            // Unknown filesystem: relief stays off.
        }
        return "";
    }

    /**
     * Bounded create + 64 KB write + fsync + delete in dir. One test per volume:
     * concurrent callers share it, and a test still stuck past the timeout fails.
     * FULL = failed on a card with under WRITE_FAULT_MIN_FREE_BYTES free (ENOSPC);
     * UNKNOWN = caller interrupted, or the test thread couldn't start.
     * A FAIL or FULL leaves the error and the free space in {@code why[0]}.
     */
    private int writeTest(StorageType type, File dir, String[] why) {
        int i = type == StorageType.USB ? 1 : 0;
        WriteTest test = writeTests.get(i);
        if (test == null || test.done.getCount() == 0) {
            WriteTest fresh = new WriteTest();
            String root = type == StorageType.USB ? usbPath : sdCardPath;
            Thread t;
            try {
                t = new Thread(() -> runWriteTest(fresh, dir, root), "WriteFaultTest");
                t.setDaemon(true);
            } catch (Throwable e) {
                return WRITE_TEST_UNKNOWN;
            }
            if (writeTests.compareAndSet(i, test, fresh)) {
                try {
                    t.start();
                } catch (Throwable e) {
                    fresh.done.countDown();  // never ran; sharers read UNKNOWN
                    return WRITE_TEST_UNKNOWN;
                }
            }
            test = writeTests.get(i);
            if (test == null) return WRITE_TEST_UNKNOWN;
        }
        try {
            if (!test.done.await(WRITE_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                why[0] = WRITE_TEST_NO_ANSWER;
                return WRITE_TEST_FAIL;  // stuck in the kernel: the card is not taking writes
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return WRITE_TEST_UNKNOWN;
        }
        if (!test.ran) return WRITE_TEST_UNKNOWN;
        if (test.ok) return WRITE_TEST_PASS;
        long free = test.freeBytesOnFail;
        why[0] = test.failure + (free >= 0 ? ", " + free / (1024 * 1024) + " MB free" : "");
        return free >= 0 && free < WRITE_FAULT_MIN_FREE_BYTES ? WRITE_TEST_FULL : WRITE_TEST_FAIL;
    }

    private static String writeTestReason(String why) {
        return why == null ? "" : ": " + why;
    }

    private static void runWriteTest(WriteTest test, File dir, String volumeRoot) {
        test.ran = true;
        // MediaStore-routed volumes (DiLink 100) rewrite names starting with a dot.
        File probe = new File(dir, RemovableStorageFs.isRouted(dir) ? "od_write_test" : ".od_write_test");
        try {
            if (!RemovableStorageFs.isDirectory(dir)) RemovableStorageFs.mkdirs(dir);
            try (java.io.FileOutputStream out = RemovableStorageFs.openOutput(probe)) {
                out.write(new byte[64 * 1024]);
                out.getFD().sync();
            }
            test.ok = true;
        } catch (Throwable e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            String prefix = probe.getPath() + ": ";
            test.failure = msg.startsWith(prefix) ? msg.substring(prefix.length()) : msg;
            try {
                // The volume root: dir itself may not exist on a card too full to mkdir.
                test.freeBytesOnFail = RemovableStorageFs.statFsAvailableBytes(volumeRoot != null ? volumeRoot : dir.getAbsolutePath());
            } catch (Throwable alsoIgnored) {
                // unknown: not treated as full
            }
        } finally {
            try { RemovableStorageFs.delete(probe); } catch (Throwable ignored) {}
            test.done.countDown();
        }
    }

    /** Re-test latched volumes off-thread, backing off 1 → 10 min. */
    private void maybeRetestWriteFaults() {
        WriteFault sd = sdWriteFault, usb = usbWriteFault;
        if (sd == null && usb == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        boolean due = (sd != null && now >= sd.retestAtMs) || (usb != null && now >= usb.retestAtMs);
        if (!due || !writeFaultRetestInFlight.compareAndSet(false, true)) return;
        try {
            Thread t = new Thread(() -> {
                try {
                    retestWriteFault(StorageType.SD_CARD);
                    retestWriteFault(StorageType.USB);
                } catch (Throwable e) {
                    logWarn("Write-fault re-test failed: " + e.getMessage());
                } finally {
                    writeFaultRetestInFlight.set(false);
                }
            }, "WriteFaultRetest");
            t.setDaemon(true);
            t.start();
        } catch (Throwable e) {
            writeFaultRetestInFlight.set(false);  // the next kick tries again
        }
    }

    private void retestWriteFault(StorageType type) {
        WriteFault f = writeFaultFor(type);
        if (f == null || android.os.SystemClock.elapsedRealtime() < f.retestAtMs) return;
        String card = type == StorageType.SD_CARD ? "SD card" : "USB drive";
        if (!isWriteFaulted(type)) {
            clearWriteFault(type, f, card + " path changed", false);
            return;
        }
        String uuid = new File(f.volumePath).getName();
        String[] sdRow = type == StorageType.SD_CARD ? publicVolumeRow(p -> p[2].equalsIgnoreCase(uuid)) : null;
        // Counted from before the write test: the read probe alone may be served from the page cache.
        long[] ioBefore = sdRow != null ? sdIoCounters(sdRow[0]) : null;
        String[] failure = new String[1];
        int result = writeTest(type, f.testDir, failure);
        if (failure[0] != null) f.reason = failure[0];
        if (result == WRITE_TEST_PASS || result == WRITE_TEST_FULL) {
            // FULL: no longer faulty, just full — the ENOSPC fallback and the reaper take over.
            String why = result == WRITE_TEST_PASS ? card + " accepts writes again"
                    : card + " is full rather than faulty";
            if (clearWriteFault(type, f, why, true)) {
                // Move a drive recording that fell back to internal back onto the card.
                maybeMigrateActiveRecordingToExternal(type, "write-fault-cleared");
                requestInterruptedClipRecovery(type);
                if (surveillanceStorageType == type) {
                    maybeMoveSurveillanceToExternal("write-fault-cleared",
                            SURV_MOVE_STABLE_MS + RECORDING_MIGRATION_SETTLE_MS,
                            RECORDING_MIGRATION_RETRY_WINDOW_MS);
                }
            }
            return;
        }
        boolean alert = false;
        boolean conclusive = false;
        long delayMs;
        synchronized (writeFaultLock) {
            if (writeFaultFor(type) != f) return;
            long now = android.os.SystemClock.elapsedRealtime();
            long onlineAt = type == StorageType.SD_CARD ? sdOnlineAtMs : usbOnlineAtMs;
            if (result == WRITE_TEST_UNKNOWN
                    || (onlineAt > 0 && now - onlineAt < WRITE_FAULT_MOUNT_SETTLE_MS)) {
                // Inconclusive, or just (re)mounted: check again soon, no backoff, no alert.
                delayMs = WRITE_FAULT_SETTLE_PERSIST_MS;
            } else {
                f.retestDelayMs = Math.min(f.retestDelayMs * 2, WRITE_FAULT_RETEST_MAX_MS);
                delayMs = f.retestDelayMs;
                alert = !f.confirmed;
                f.confirmed = true;
                conclusive = true;
            }
            f.retestAtMs = now + delayMs;
        }
        logWarn(card + " still refuses writes (" + f.testDir + writeTestReason(failure[0])
            + "); next re-test in " + delayMs / 1000 + " s"
            + (ioBefore == null ? "" : readerActivity(ioBefore, sdIoCounters(sdRow[0]))));
        if (conclusive && ioBefore != null && probeSdStuck(f, sdRow[0], ioBefore)) return;  // a remount can't help
        // Alert only once a re-test confirms it, so a one-off glitch stays silent.
        if (alert) notifyWriteFault(type, f);
        if (conclusive) requestWriteFaultRecovery(type, "re-test");
    }

    /** Whether the failed write test, or else a read, shows I/O that never reaches the reader. */
    private boolean probeSdStuck(WriteFault f, String volumeId, long[] before) {
        if (!isIoClassWriteFailure(f.reason)) return false;
        if (isSdStillStuck(sdIoCounters(volumeId))) {
            restartStuckReader();
            return true;
        }
        long[] after = sdIoCounters(volumeId);
        if (refusedWithoutReader(f.reason, before, after)) {
            markSdStuck(volumeId, after, "a write failed with an I/O error, but the card reader was never asked");
            return true;
        }
        if (checkSdStuck(volumeId, before)) return true;
        readProbe(f.testDir, f.volumePath);
        return checkSdStuck(volumeId, before);
    }

    private boolean isSdStillStuck(long[] io) {
        return io != null && io[1] == sdStuckAtRequests;
    }

    /** True when the I/O since {@code before} failed inside the kernel; then the card's reader has to start anew. */
    private boolean checkSdStuck(String volumeId, long[] before) {
        long[] after = sdIoCounters(volumeId);
        if (!failedBeforeReader(before, after)) return false;
        markSdStuck(volumeId, after, (after[0] - before[0]) + " I/Os ended without a request to the card reader");
        return true;
    }

    private void markSdStuck(String volumeId, long[] after, String why) {
        if (sdStuckAtRequests == -1) sdStuckTold = sdStuckWaitTold = false;
        sdStuckVolumeId = volumeId;
        sdStuckAtRequests = after[1];
        logWarn("SD volume " + volumeId + " is stuck: " + why + " — not remounting it");
        restartStuckReader();
    }

    /** Every 30 s: a card that got stuck while driving comes back once the car is parked. */
    private void checkStuckReader() {
        if (sdStuckAtRequests >= 0 && isSdStillStuck(sdIoCounters(sdStuckVolumeId))) restartStuckReader();
    }

    /** Off-thread, see {@link SdReaderPowerCycle}. Not while driving: the driver hears then that it happens afterwards. */
    private void restartStuckReader() {
        if (!daemonMaintenanceStarted.get()) return;  // the camera daemon's job
        if (!isStuckCardRestartSupported() || readerStaysPowered || isUsbDriveInUse()) {
            tellSdStuck();
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (!mayRestartReader()) {
            if (!isCarOff()) {
                readerWaitsSinceMs = -1;
                tellSdStuckUntilParked();
            } else if (readerWaitsSinceMs < 0) {
                readerWaitsSinceMs = now;
            } else if (now - readerWaitsSinceMs > READER_WAIT_MS) {
                tellSdStuck();
            }
            return;
        }
        readerWaitsSinceMs = -1;
        if (!readerRestartRunning.compareAndSet(false, true)) return;
        if (!readerRestartBudget.take(now)) {
            readerRestartRunning.set(false);
            if (readerRestartBudget.isSpent(now)) tellSdStuck();
            return;
        }
        Thread t = new Thread(() -> {
            boolean gaveUp = false;
            try {
                gaveUp = !runReaderRestart(sdStuckVolumeId);
            } catch (Throwable e) {
                // Anything else can go better the next time.
                gaveUp = readerStaysPowered = e instanceof SdReaderPowerCycle.StillPoweredException;
                logWarn("SD card reader did not start anew: " + e.getMessage());
            } finally {
                readerRestartRunning.set(false);
            }
            if (gaveUp) tellSdStuck();
        }, "SdReaderRestart");
        t.setDaemon(true);
        t.start();
    }

    /** What has to hold before the screen sleeps. What can't be read counts against it. */
    private boolean mayRestartReader() {
        // Switching off takes the head unit a while, with wake-ups of its own.
        return isCarOff() && android.os.SystemClock.elapsedRealtime()
                - com.overdrive.app.monitor.AccMonitor.lastAccOffEdgeElapsedMs() > 60_000L
                && com.overdrive.app.power.StealthPanel.isPanelOff(com.overdrive.app.daemon.CameraDaemon.getAppContext())
                && !isAnyClipEncoderWriting() && !sdCardFormatActive
                && !com.overdrive.app.config.ServiceVisit.isHidden()
                && !com.overdrive.app.byd.BydDataCollector.getInstance().isUpdateInstalling();
    }

    /** The USB drive loses its power with the reader. */
    private boolean isUsbDriveInUse() {
        return usbAvailable && (recordingsStorageType == StorageType.USB || surveillanceStorageType == StorageType.USB
                || tripsStorageType == StorageType.USB);
    }

    /** True when the card is mounted again. */
    private boolean runReaderRestart(String volumeId) throws Exception {
        File partition = blockDevice(volumeId);
        if (partition == null) throw new java.io.IOException(volumeId + " is gone");
        SdReaderPowerCycle.Screen screen = SdReaderPowerCycle.screen(
                com.overdrive.app.daemon.CameraDaemon.getAppContext());
        if (!mountLock.tryLock(MOUNT_LOCK_ACQUIRE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw new java.io.IOException("another mount pass is running");
        }
        writeFaultRemountClass = "SD";
        try {
            if (sdCardFormatActive || !isSdStillStuck(sdIoCounters(volumeId))) {
                throw new java.io.IOException("the card changed meanwhile");
            }
            unmountStuckCard(volumeId);
            logInfo("SD card is stuck and the car is parked: the screen sleeps until the card reader has lost its power");
            long ms = SdReaderPowerCycle.run(screen, partition::exists, StorageManager::isCarOff);
            logInfo("SD card reader lost its power after " + ms / 1000 + " s, the screen is awake again");
            sdCardAvailable = false;  // its next mount counts as the card coming back
            unreadableSdRetry.reset();
        } finally {
            writeFaultRemountClass = null;
            mountLock.unlock();
        }
        // Android checks a new card and mounts it by itself, which takes a while for a big one.
        long until = android.os.SystemClock.elapsedRealtime() + READER_REMOUNT_MS;
        while (android.os.SystemClock.elapsedRealtime() < until) {
            Thread.sleep(2_000L);
            if (ensureVolumeMounted("SD", true, true)) return true;
        }
        logWarn("SD card did not come back with its reader");
        return false;
    }

    /** {@code sm unmount} of a stuck card, unless vold would have to kill one of our processes for it. */
    private void unmountStuckCard(String volumeId) throws java.io.IOException {
        String[] row = publicVolumeRow(p -> p[0].equals(volumeId));
        if (row == null || !row[1].startsWith("mounted")) return;
        String holder = findOverdriveFileHolderBounded(row[2]);
        if (holder != null) throw new java.io.IOException(holder);
        Process p = Runtime.getRuntime().exec(new String[]{"sm", "unmount", volumeId});
        ProcessLines out = readProcessLinesBounded(p, true, SM_UNMOUNT_TIMEOUT_MS, "sm unmount " + volumeId);
        logInfo("sm unmount " + volumeId + " exit code: " + out.exitCode);
        row = publicVolumeRow(r -> r[0].equals(volumeId));
        if (row != null && row[1].startsWith("mounted")) throw new java.io.IOException(volumeId + " can't be unmounted");
    }

    /** Once per outage. */
    private void tellSdStuckUntilParked() {
        if (sdStuckAtRequests == -1 || sdStuckTold || sdStuckWaitTold) return;
        sdStuckWaitTold = true;
        notifySdStuck("notifications.storage_stuck_title_sd_auto", "notifications.storage_stuck_body_sd_drive");
    }

    /** Once per outage: only a head unit restart is left. */
    private void tellSdStuck() {
        if (sdStuckAtRequests == -1 || sdStuckTold) return;
        sdStuckTold = true;
        logWarn("Only a head unit restart is left to bring the SD card back");
        boolean auto = isStuckCardRestartOn();
        notifySdStuck(auto ? "notifications.storage_stuck_title_sd_auto" : "notifications.storage_stuck_title_sd",
                auto ? "notifications.storage_stuck_body_sd_auto" : "notifications.storage_stuck_body_sd");
    }

    public static boolean isStuckCardRestartSupported() {
        return StuckCardRestart.supported(Build.PRODUCT, Build.DEVICE, Build.VERSION.SDK_INT);
    }

    /** The driver's choice; see {@link StuckCardRestart}. */
    public static boolean isStuckCardRestartOn() {
        return isStuckCardRestartSupported() && storageSettings().optBoolean("sdStuckRestart", false);
    }

    public static boolean setStuckCardRestart(boolean on) {
        return saveStorageSetting("sdStuckRestart", on);
    }

    private static JSONObject storageSettings() {
        JSONObject storage = com.overdrive.app.config.UnifiedConfigManager.loadConfig().optJSONObject("storage");
        return storage != null ? storage : new JSONObject();
    }

    private static boolean isCarOff() {
        return com.overdrive.app.monitor.AccMonitor.isAccStateAuthoritative()
                && !com.overdrive.app.monitor.AccMonitor.isAccOn();
    }

    /** Every 30 s: finds a stuck card while the car is parked, and restarts the head unit if the driver chose that. */
    private void checkStuckCardRestart() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (!stuckCardRestart.offLongEnough(isCarOff(), now) || !isStuckCardRestartOn()) return;
        File dir = sdCardRecordingsDir;
        boolean stuck = sdStuckAtRequests >= 0;
        if (stuck ? !sdStuckTold  // starting its reader anew may still help
                        || !StuckCardRestart.dayPassed(lastStuckCardRestart(), System.currentTimeMillis())
                        || !mayRestartForStuckCard()
                : dir == null || sdWriteFault != null || !stuckCardRestart.testDue(now)) return;
        if (!stuckCardJobRunning.compareAndSet(false, true)) return;
        Thread job = new Thread(() -> {
            try {
                if (!stuck) {
                    reportWriteFault(dir, false);  // a refused write is tried again, and that shows whether it is stuck
                } else if (!StuckCardRestart.run(this::mayRestartForStuckCard, lastStuckCardRestart(),
                        System.currentTimeMillis(), StorageManager::noteStuckCardRestart, () -> {
                            logWarn("SD card is stuck and the car is parked: restarting the head unit in 20 s");
                            notifySdStuck("notifications.storage_restart_title_sd", "notifications.storage_restart_body_sd");
                        }, 20_000L, com.overdrive.app.server.VehicleControlApiHandler::restartHeadUnit)) {
                    logInfo("Head unit restart for the SD card called off");
                }
            } catch (Throwable e) {
                logWarn("Stuck SD card check failed: " + e.getMessage());
            } finally {
                stuckCardJobRunning.set(false);
            }
        }, "StuckCardRestart");
        job.setDaemon(true);
        job.start();
    }

    /** What has to hold at the moment of the restart. What can't be read counts against it. */
    private boolean mayRestartForStuckCard() {
        return isStuckCardRestartOn() && isCarOff() && isSdStillStuck(sdIoCounters(sdStuckVolumeId))
                && !isAnyClipEncoderWriting() && !sdCardFormatActive
                && !com.overdrive.app.config.ServiceVisit.isHidden()
                && com.overdrive.app.byd.routing.DrivingSafetyGuard.getIviRebootBlockReason() == null
                && !com.overdrive.app.byd.BydDataCollector.getInstance().isUpdateInstalling();
    }

    private static long lastStuckCardRestart() {
        return storageSettings().optLong("sdStuckRestartAtMs", 0L);
    }

    private static boolean noteStuckCardRestart(long atMs) {
        return saveStorageSetting("sdStuckRestartAtMs", atMs);
    }

    private static boolean saveStorageSetting(String key, Object value) {
        try {
            return com.overdrive.app.config.UnifiedConfigManager.updateSection("storage",
                    new JSONObject().put(key, value));
        } catch (org.json.JSONException e) {
            return false;
        }
    }

    /** I/O counters of the disk behind an SD volume id, or null (see {@link #scsiIoCounters}). */
    private static long[] sdIoCounters(String volumeId) {
        File node = blockDevice(volumeId);
        if (node == null) return null;
        return scsiIoCounters(new File(node, "partition").exists() ? node.getParentFile() : node);
    }

    /** The sysfs folder of a volume's block device, or null when it is gone. */
    private static File blockDevice(String volumeId) {
        int[] dev = volumeId == null ? null : parsePublicVolumeDevice(volumeId);
        if (dev == null) return null;
        try {
            File node = new File("/sys/dev/block/" + dev[0] + ":" + dev[1]);
            return node.exists() ? node.getCanonicalFile() : null;
        } catch (java.io.IOException e) {
            return null;
        }
    }

    /**
     * {I/Os the block layer completed, requests sent to the device, requests it answered}, or null when
     * unknown (not a SCSI disk) or when the kernel can clear a media change itself (it has an events
     * file): a remount may work there.
     */
    static long[] scsiIoCounters(File disk) {
        String[] names = disk.list();
        if (names == null || java.util.Arrays.asList(names).contains("events")) return null;
        try {
            long requests = Long.decode(readSysfsLine(disk, "device/iorequest_cnt"));
            long answered = Long.decode(readSysfsLine(disk, "device/iodone_cnt"));
            String[] stat = readSysfsLine(disk, "stat").split("\\s+");  // [0] reads, [4] writes
            return new long[]{Long.parseLong(stat[0]) + Long.parseLong(stat[4]), requests, answered};
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** I/Os completed while the device neither got nor answered a request: the kernel failed them itself. */
    static boolean failedBeforeReader(long[] before, long[] after) {
        return before != null && after != null
                && after[0] - before[0] >= 2 && after[1] == before[1] && after[2] == before[2];
    }

    /**
     * An access ended in {@code error}, an I/O error, while the device neither got nor answered a request. On a stuck card
     * exFAT refuses everything by itself, so not even an I/O is counted.
     */
    static boolean refusedWithoutReader(String error, long[] before, long[] after) {
        return error != null && error.contains("EIO") && before != null && after != null
                && after[1] == before[1] && after[2] == before[2];
    }

    /** For the log: what reached the reader since {@code before}. */
    private static String readerActivity(long[] before, long[] after) {
        if (after == null) return "; reader counters gone";
        return "; card reader: " + (after[1] - before[1]) + " requests, " + (after[2] - before[2]) + " answers, "
            + (after[0] - before[0]) + " I/Os ended (" + after[1] + " requests in all)";
    }

    /** Clears type's latch iff it is still {@code f}; a passed re-test arms flap detection. */
    private boolean clearWriteFault(StorageType type, WriteFault f, String why, boolean passedRetest) {
        synchronized (writeFaultLock) {
            if (writeFaultFor(type) != f) return false;
            if (type == StorageType.SD_CARD) sdWriteFault = null; else usbWriteFault = null;
            int i = type == StorageType.USB ? 1 : 0;
            writeFaultClearedAtMs[i] = passedRetest ? android.os.SystemClock.elapsedRealtime() : 0;
            writeFaultClearedDelayMs[i] = f.retestDelayMs;
            if (passedRetest && i == 0) sdStuckAtRequests = -1;
        }
        logInfo("Write fault cleared (" + why + "): " + f.testDir);
        markStorageDirty();  // idle gate: the pools rescope back to the card
        return true;
    }

    /** A (re)mount: stamp the settle window and re-test a latched volume right away. */
    private void onVolumeOnlineForWriteFault(StorageType type) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (type == StorageType.SD_CARD) sdOnlineAtMs = now; else usbOnlineAtMs = now;
        synchronized (writeFaultLock) {
            WriteFault f = writeFaultFor(type);
            if (f == null) return;
            f.retestAtMs = now;
        }
        maybeRetestWriteFaults();
    }

    /** Re-test a latched volume now; a conclusive failure requests a remount as usual. */
    private void retestWriteFaultNow(StorageType type) {
        synchronized (writeFaultLock) {
            WriteFault f = writeFaultFor(type);
            if (f == null) return;
            f.retestAtMs = android.os.SystemClock.elapsedRealtime();
        }
        maybeRetestWriteFaults();
    }

    private static boolean isIoClassWriteFailure(String reason) {
        return reason != null && WRITE_FAULT_IO_ERRNO.matcher(reason).find();
    }

    /** One budgeted remount of a confirmed I/O-fault volume, off-thread; a no-op otherwise. */
    private void requestWriteFaultRecovery(StorageType type, String trigger) {
        WriteFault f = writeFaultFor(type);
        if (f == null || !isWriteFaulted(type)) return;
        int i = type == StorageType.USB ? 1 : 0;
        long now = android.os.SystemClock.elapsedRealtime();
        boolean start = false;
        boolean logNotIo = false;
        synchronized (writeFaultLock) {
            if (writeFaultFor(type) != f || !f.confirmed) return;
            long onlineAt = type == StorageType.SD_CARD ? sdOnlineAtMs : usbOnlineAtMs;
            if (onlineAt > 0 && now - onlineAt < WRITE_FAULT_MOUNT_SETTLE_MS) return;
            loadRemountBudgetLocked();
            if (writeFaultRemountAtMs[i] != 0 && now - writeFaultRemountAtMs[i] < WRITE_FAULT_REMOUNT_GAP_MS) return;
            if (writeFaultRemountPrevAtMs[i] != 0
                    && now - writeFaultRemountPrevAtMs[i] < WRITE_FAULT_REMOUNT_WINDOW_MS) {
                return;
            }
            if (!isIoClassWriteFailure(f.reason)) {
                logNotIo = !f.recoverySkipLogged;
                f.recoverySkipLogged = true;
            } else {
                start = writeFaultRecoveryInFlight.compareAndSet(false, true);
            }
        }
        String card = type == StorageType.SD_CARD ? "SD card" : "USB drive";
        if (logNotIo) {
            logInfo(card + " refuses writes" + writeTestReason(f.reason)
                + " — not an I/O error, so it is not remounted");
        }
        if (!start) return;
        try {
            Thread t = new Thread(() -> {
                try {
                    runWriteFaultRecovery(type, f, trigger);
                } catch (Throwable e) {
                    logWarn(card + " remount failed: " + e.getMessage());
                } finally {
                    writeFaultRecoveryInFlight.set(false);
                }
            }, "WriteFaultRecovery");
            t.setDaemon(true);
            t.start();
        } catch (Throwable e) {
            writeFaultRecoveryInFlight.set(false);
        }
    }

    /** True when path is a file under the internal recordings folder. */
    private boolean isInternalRecordingPath(String path) {
        File dir = internalRecordingsDir;
        return path != null && dir != null && path.startsWith(dir.getAbsolutePath() + File.separator);
    }

    /** sm unmount + sm mount of the volume's own id; the came-online hook then re-tests it. */
    private void runWriteFaultRecovery(StorageType type, WriteFault f, String trigger) {
        boolean sd = type == StorageType.SD_CARD;
        int i = sd ? 0 : 1;
        String card = sd ? "SD card" : "USB drive";
        String uuid = new File(f.volumePath).getName();
        // A card reached through MediaStore is mounted for another user, whose readers vold would kill.
        if (RemovableStorageFs.isRouted(f.volumePath)) {
            logRemountSkip(i, card + " remount skipped: mounted for another user");
            return;
        }
        // Only the lone mounted public volume: with another one mounted, discovery's
        // single-volume tiebreaker could take it for the SD card while this one is down.
        java.util.List<String[]> mounted = mountedPublicVolumes();
        if (mounted == null || mounted.size() != 1 || !mounted.get(0)[2].equalsIgnoreCase(uuid)) {
            logRemountSkip(i, card + " remount skipped: "
                + (mounted == null ? "sm list-volumes did not answer"
                    : mounted.size() == 1 ? "sm lists no mounted volume " + uuid
                    : mounted.size() + " public volumes are mounted"));
            return;
        }
        String volumeId = mounted.get(0)[0];
        // A readable card may have a reader in any process (the app plays clips from it), and vold
        // kills every holder: only a card that cannot even be read is remounted.
        Boolean readable = readProbe(f.testDir, f.volumePath);
        if (readable == null || readable) {
            logRemountSkip(i, card + " remount skipped: "
                + readProbeSkipReason(readable));
            return;
        }
        // vold kills every process holding a file on a volume it unmounts.
        String holder = findOverdriveFileHolderBounded(uuid);
        if (holder != null) {
            logRemountSkip(i, card + " remount skipped: " + holder);
            return;
        }
        boolean lockHeld;
        try {
            lockHeld = mountLock.tryLock(MOUNT_LOCK_ACQUIRE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            lockHeld = false;
        }
        if (!lockHeld) {
            logRemountSkip(i, card + " remount postponed: another mount pass is running");
            return;
        }
        String sdPathBefore = sdCardPath, usbPathBefore = usbPath;
        boolean sdBeforeLive = false, usbBeforeLive = false, unmounted = false, back = false;
        writeFaultRemountClass = sd ? "SD" : "USB";
        try {
            if (writeFaultFor(type) != f || !isWriteFaulted(type)) return;
            mounted = mountedPublicVolumes();
            if (mounted == null || mounted.size() != 1 || !mounted.get(0)[0].equals(volumeId)) {
                logRemountSkip(i, card + " remount skipped: the mounted volumes changed");
                return;
            }
            long[] ioBefore = sd ? sdIoCounters(volumeId) : null;
            readable = readProbe(f.testDir, f.volumePath);
            if (readable == null || readable) {
                logRemountSkip(i, card + " remount skipped: "
                    + readProbeSkipReason(readable));
                return;
            }
            if (isSdStillStuck(ioBefore) || checkSdStuck(volumeId, ioBefore)) return;
            holder = findOverdriveFileHolderBounded(uuid);
            if (holder != null) {
                logRemountSkip(i, card + " remount skipped: " + holder);
                return;
            }
            synchronized (writeFaultLock) {
                writeFaultRemountPrevAtMs[i] = writeFaultRemountAtMs[i];
                writeFaultRemountAtMs[i] = android.os.SystemClock.elapsedRealtime();
            }
            saveRemountBudget();
            logWarn(card + " still refuses writes" + writeTestReason(f.reason)
                + " — remounting " + volumeId + " (" + trigger + ")");
            Process p = Runtime.getRuntime().exec(new String[]{"sm", "unmount", volumeId});
            ProcessLines out = readProcessLinesBounded(p, true, SM_UNMOUNT_TIMEOUT_MS, "sm unmount " + volumeId);
            java.util.List<String> unmountOut = new java.util.ArrayList<>(out.lines);
            logInfo("sm unmount " + volumeId + " exit code: " + out.exitCode
                + (unmountOut.isEmpty() ? "" : ", output: " + String.join(" | ", unmountOut)));
            sdPathBefore = sdCardPath;
            usbPathBefore = usbPath;
            sdBeforeLive = sdCardAvailable && sdCardPath != null && isPathLikelyMounted(sdCardPath);
            usbBeforeLive = usbAvailable && usbPath != null && isPathLikelyMounted(usbPath);
            // -1 is a timed-out sm whose unmount may still have happened; > 0 is a refusal.
            unmounted = out.exitCode <= 0 && !(sd ? sdBeforeLive : usbBeforeLive);
            if (unmounted) {
                back = mountPublicVolumeLocked(sd, volumeId, uuid);
                if (back && sd) {
                    sdWatchdogConsecutiveFailures = 0;
                    sdFallbackRecoveryDone = false;
                } else if (back) {
                    usbWatchdogConsecutiveFailures = 0;
                    usbFallbackRecoveryDone = false;
                }
                // A failed mount leaves the fields alone: the VolumeWatchdog recovers a vanished mount.
            } else {
                logWarn(card + " is still mounted after sm unmount — left as it is");
            }
        } catch (Exception e) {
            logWarn(card + " remount failed: " + e.getMessage());
        } finally {
            writeFaultRemountClass = null;
            mountLock.unlock();
        }
        if (!unmounted) return;
        if (back) {
            notifyIfVolumeCameOnline(sdBeforeLive, usbBeforeLive, sdPathBefore, usbPathBefore,
                card + " write-fault remount");
            logInfo(card + " is mounted again after the remount — re-testing writes");
        } else {
            String state = publicVolumeState(volumeId, uuid);
            logWarn(card + " did not come back after the remount"
                + (state != null ? " (sm state: " + state + ")" : "")
                + " — restarting the head unit usually brings it back");
        }
    }

    /** {@code sm mount} of one known volume id, then the same commit as ensureVolumeMountedLocked. */
    private boolean mountPublicVolumeLocked(boolean sd, String volumeId, String uuid) throws java.io.IOException {
        Process p = Runtime.getRuntime().exec(new String[]{"sm", "mount", volumeId});
        ProcessLines out = readProcessLinesBounded(p, true, 8_000, "sm mount " + volumeId);
        java.util.List<String> lines = new java.util.ArrayList<>(out.lines);
        logInfo("sm mount " + volumeId + " exit code: " + out.exitCode
            + (lines.isEmpty() ? "" : ", output: " + String.join(" | ", lines)));
        if (out.exitCode != 0) return false;
        String mountPath = "/storage/" + uuid;
        pathProbeWedgedUntilMs.remove(mountPath);
        for (int n = 0; n < 20; n++) {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (isPathLikelyMounted(mountPath)) {
                if (sd) {
                    sdCardPath = mountPath;
                    sdCardAvailable = true;
                    learnSdUuid(uuid);
                    initSdCardDirectories();
                } else {
                    usbPath = mountPath;
                    usbAvailable = true;
                    initUsbDirectories();
                }
                updateActiveDirectories();
                reclampLimitsToMountedCeilings();
                return true;
            }
        }
        return false;
    }

    /**
     * A 64 KB read mid-way through the oldest file near dir: TRUE read, FALSE failed, null when it
     * did not finish or found no file to read.
     */
    private static Boolean readProbe(File dir, String volumeRoot) {
        final Boolean[] ok = {null};
        Thread t = startBoundedWorker(readProbeThread, () -> ok[0] = readOneFile(dir, volumeRoot),
                "WriteFaultReadProbe");
        return t == null || t.isAlive() ? null : ok[0];
    }

    private static String readProbeSkipReason(Boolean readable) {
        if (readable != null) return "it can still be read";
        Thread t = readProbeThread.get();
        return t != null && t.isAlive() ? "a read test did not finish" : "a read test found no file to read";
    }

    /** Runs r on a daemon thread and waits HOLDER_CHECK_TIMEOUT_MS; null while an earlier one is still alive. */
    private static Thread startBoundedWorker(java.util.concurrent.atomic.AtomicReference<Thread> slot,
                                             Runnable r, String name) {
        Thread prior = slot.get();
        if (prior != null && prior.isAlive()) return null;
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        if (!slot.compareAndSet(prior, t)) return null;
        try {
            t.start();
            t.join(HOLDER_CHECK_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Throwable e) {
            return null;
        }
        return t;
    }

    private static Boolean readOneFile(File dir, String volumeRoot) {
        java.util.List<File> dirs = new java.util.ArrayList<>();
        if (dir != null) {
            dirs.add(dir);
            if (dir.getParentFile() != null) dirs.add(dir.getParentFile());
        }
        File root = new File(volumeRoot);
        dirs.add(root);
        File[] top = root.listFiles();
        if (top == null) return Boolean.FALSE;  // the volume root itself cannot be listed
        // Our own folders: a listing or stat that fails there is the card, not a permission.
        java.util.Set<File> ours = new java.util.HashSet<>();
        File base = new File(root, "Overdrive");
        ours.add(base);
        if (dir != null) ours.add(dir);
        File[] sub = base.listFiles();
        if (sub != null) {
            for (File x : sub) {
                if (x.isDirectory()) {
                    ours.add(x);
                    if (!dirs.contains(x)) dirs.add(x);
                }
            }
        }
        for (File x : top) {
            if (x.isDirectory() && dirs.size() < 16 && !dirs.contains(x)) dirs.add(x);
        }
        int failed = 0;
        // Oldest files first (least likely to be cached); a gone or shrunk file says nothing.
        java.util.List<File> candidates = new java.util.ArrayList<>();
        for (File d : dirs) {
            File[] files = d.listFiles();
            if (files == null) {
                if (ours.contains(d) && isIoFailure(d) && ++failed >= 2) return Boolean.FALSE;
                continue;
            }
            for (File x : files) {
                if (x.isFile() && x.length() > 0) {
                    candidates.add(x);
                } else if (ours.contains(d) && !x.isDirectory() && isIoFailure(x) && ++failed >= 2) {
                    return Boolean.FALSE;  // listed, but its stat fails
                }
            }
            if (candidates.size() >= 8) break;
        }
        candidates.sort((a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        byte[] buf = new byte[64 * 1024];
        for (File x : candidates) {
            java.io.FileDescriptor fd = null;
            try {
                fd = android.system.Os.open(x.getPath(), android.system.OsConstants.O_RDONLY, 0);
                android.system.Os.lseek(fd, x.length() / 2, android.system.OsConstants.SEEK_SET);
                if (android.system.Os.read(fd, buf, 0, buf.length) > 0) return Boolean.TRUE;
            } catch (android.system.ErrnoException e) {
                // ENOENT: deleted or renamed since the listing, which says nothing about the card.
                if (e.errno != android.system.OsConstants.ENOENT && ++failed >= 2) return Boolean.FALSE;
            } catch (Exception e) {
                if (++failed >= 2) return Boolean.FALSE;
            } finally {
                if (fd != null) {
                    try {
                        android.system.Os.close(fd);
                    } catch (Exception ignored) {
                        // closing a read-only fd
                    }
                }
            }
        }
        return null;  // fewer than two files could be tried
    }

    /** f's stat fails with an I/O-class errno, or f is a directory that stats but cannot be listed. */
    private static boolean isIoFailure(File f) {
        try {
            android.system.StructStat st = android.system.Os.stat(f.getPath());
            return android.system.OsConstants.S_ISDIR(st.st_mode) && f.listFiles() == null;
        } catch (android.system.ErrnoException e) {
            int n = e.errno;
            return n == android.system.OsConstants.EIO || n == android.system.OsConstants.ENXIO
                    || n == android.system.OsConstants.ENODEV || n == android.system.OsConstants.ENOTCONN
                    || n == 108;  // ESHUTDOWN, not in OsConstants
        }
    }

    private static String bootId() {
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/sys/kernel/random/boot_id"))) {
            String id = r.readLine();
            return id != null ? id.trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private void loadRemountBudgetLocked() {
        if (writeFaultRemountLoaded) return;
        writeFaultRemountLoaded = true;
        try (BufferedReader r = new BufferedReader(new FileReader(WRITE_FAULT_REMOUNT_FILE))) {
            String line = r.readLine();
            String[] p = line != null ? line.trim().split("\\s+") : new String[0];
            String boot = bootId();
            if (p.length != 5 || boot.isEmpty() || !p[0].equals(boot)) return;
            long now = android.os.SystemClock.elapsedRealtime();
            long[] v = new long[4];
            for (int k = 0; k < 4; k++) {
                v[k] = Long.parseLong(p[k + 1]);
                if (v[k] < 0 || v[k] > now) return;
            }
            writeFaultRemountAtMs[0] = v[0];
            writeFaultRemountPrevAtMs[0] = v[1];
            writeFaultRemountAtMs[1] = v[2];
            writeFaultRemountPrevAtMs[1] = v[3];
        } catch (Exception ignored) {
            // no file yet, or from another boot: the in-memory budget starts empty
        }
    }

    private void saveRemountBudget() {
        String line;
        synchronized (writeFaultLock) {
            line = bootId() + " " + writeFaultRemountAtMs[0] + " " + writeFaultRemountPrevAtMs[0]
                + " " + writeFaultRemountAtMs[1] + " " + writeFaultRemountPrevAtMs[1] + "\n";
        }
        File tmp = new File(WRITE_FAULT_REMOUNT_FILE + ".tmp");
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
            out.write(line.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        } catch (Exception e) {
            return;
        }
        if (!tmp.renameTo(new File(WRITE_FAULT_REMOUNT_FILE))) tmp.delete();
    }

    private void logRemountSkip(int i, String msg) {
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (writeFaultLock) {
            if (writeFaultRemountSkipLogAtMs[i] != 0
                    && now - writeFaultRemountSkipLogAtMs[i] < WRITE_FAULT_RETEST_MIN_MS) {
                return;
            }
            writeFaultRemountSkipLogAtMs[i] = now;
        }
        logWarn(msg);
    }

    /** {id, state, uuid} of the first public volume row matching, or null. */
    private static String[] publicVolumeRow(java.util.function.Predicate<String[]> match) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"sm", "list-volumes", "all"});
            ProcessLines out = readProcessLinesBounded(p, false, 4_000, "sm list-volumes (write fault)");
            for (String line : new java.util.ArrayList<>(out.lines)) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 3 && isPublicVolumeId(parts[0]) && match.test(parts)) return parts;
            }
        } catch (Exception ignored) {
            // unknown: callers treat it as no row
        }
        return null;
    }

    /** {id, state, uuid} of every mounted public volume, or null when the listing is incomplete. */
    private static java.util.List<String[]> mountedPublicVolumes() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"sm", "list-volumes", "all"});
            ProcessLines out = readProcessLinesBounded(p, false, 4_000, "sm list-volumes (write fault)");
            if (!out.complete) return null;
            java.util.List<String[]> rows = new java.util.ArrayList<>();
            for (String line : new java.util.ArrayList<>(out.lines)) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 3 && isPublicVolumeId(parts[0]) && parts[1].startsWith("mounted")) {
                    rows.add(parts);
                }
            }
            return rows;
        } catch (Exception e) {
            return null;
        }
    }

    private static String publicVolumeState(String volumeId, String uuid) {
        String[] row = publicVolumeRow(p -> p[0].equals(volumeId) || p[2].equalsIgnoreCase(uuid));
        return row != null ? row[1] : null;
    }

    /** {@link #findOverdriveFileHolder} on a worker; a check that does not finish counts as a holder. */
    private static String findOverdriveFileHolderBounded(String uuid) {
        final String[] holder = {null};
        Thread t = startBoundedWorker(holderCheckThread, () -> holder[0] = findOverdriveFileHolder(uuid),
                "WriteFaultHolderCheck");
        if (t == null) return "the open-file check did not run";
        if (t.isAlive()) return "the open-file check did not finish";
        return holder[0];
    }

    /**
     * What vold's unmount would kill among this uid's processes (every daemon runs as it): an fd,
     * cwd or file mapping on volume {@code uuid}. The app runs as another uid and is not visible here.
     */
    private static String findOverdriveFileHolder(String uuid) {
        if (uuid == null || uuid.isEmpty()) return "the volume has no uuid";
        int uid = android.os.Process.myUid();
        String needle = "/" + uuid;
        File[] procs = new File("/proc").listFiles();
        if (procs == null) return "/proc is not readable";
        java.util.List<String> hidden = new java.util.ArrayList<>();
        for (File proc : procs) {
            String pid = proc.getName();
            if (pid.isEmpty() || !Character.isDigit(pid.charAt(0))) continue;
            try {
                if (android.system.Os.stat(proc.getPath()).st_uid != uid) continue;
            } catch (Exception e) {
                continue;  // exited
            }
            String comm = readSysfsLine(proc, "comm");
            String who = comm + " (pid " + pid + ")";
            File[] fds = new File(proc, "fd").listFiles();
            if (fds == null) {
                if (!proc.exists()) continue;
                // adbd always runs as this uid with an unreadable fd table; it opens card files only for adb push/pull.
                if (!"adbd".equals(comm)) hidden.add(who);
                continue;
            }
            for (File fd : fds) {
                String target = readlinkQuietly(fd.getPath());
                if (isOnVolume(target, needle)) return who + " has " + target + " open";
            }
            if (isOnVolume(readlinkQuietly(proc.getPath() + "/cwd"), needle)) return who + " runs in it";
            try (BufferedReader maps = new BufferedReader(new FileReader(new File(proc, "maps")))) {
                String line;
                while ((line = maps.readLine()) != null) {
                    if (line.contains(needle + "/")) return who + " maps a file on it";
                }
            } catch (Exception ignored) {
                // exited, or no maps
            }
        }
        return hidden.isEmpty() ? null : String.join(", ", hidden) + " cannot be inspected";
    }

    static boolean isOnVolume(String path, String needle) {
        return path != null && (path.contains(needle + "/") || path.endsWith(needle));
    }

    private static String readlinkQuietly(String path) {
        try {
            return android.system.Os.readlink(path);
        } catch (Exception e) {
            return null;
        }
    }

    /** Logs the faulted volume's sm row, block device, USB reader and kernel log, once per gap. */
    private void captureWriteFaultDiagnosticsAsync(StorageType type, String volumePath) {
        int i = type == StorageType.USB ? 1 : 0;
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (writeFaultLock) {
            if (writeFaultDiagAtMs[i] != 0 && now - writeFaultDiagAtMs[i] < WRITE_FAULT_DIAG_GAP_MS) return;
            writeFaultDiagAtMs[i] = now;
        }
        try {
            Thread t = new Thread(() -> {
                try {
                    logWriteFaultDiagnostics(type, volumePath);
                } catch (Throwable e) {
                    logDebug("Write-fault diagnostics failed: " + e.getMessage());
                }
            }, "WriteFaultDiag");
            t.setDaemon(true);
            t.start();
        } catch (Throwable ignored) {
            // best-effort
        }
    }

    private void logWriteFaultDiagnostics(StorageType type, String volumePath) {
        String uuid = new File(volumePath).getName();
        StringBuilder sb = new StringBuilder(type == StorageType.SD_CARD ? "SD card" : "USB drive")
            .append(" write-fault diagnostics for ").append(volumePath)
            .append("\n  sys.byd.isSDExist=").append(getSystemProperty("sys.byd.isSDExist"));
        String[] row = publicVolumeRow(p -> p[2].equalsIgnoreCase(uuid));
        sb.append("\n  sm: ").append(row != null ? String.join(" ", row) : "no row for " + uuid);
        int[] dev = row != null ? parsePublicVolumeDevice(row[0]) : null;
        if (dev != null) appendBlockDeviceChain(sb, dev[0], dev[1]);
        java.util.List<String> kernel = kernelLogTail(40);
        sb.append("\n  kernel log, ").append(kernel.size()).append(" storage lines:");
        for (String line : kernel) {
            sb.append("\n    ").append(line.length() > 240 ? line.substring(0, 240) : line);
        }
        logWarn(sb.toString());
    }

    private static void appendBlockDeviceChain(StringBuilder sb, int major, int minor) {
        try {
            File real = new File("/sys/dev/block/" + major + ":" + minor).getCanonicalFile();
            sb.append("\n  block device: ").append(real.getPath());
            for (File d = real; d != null; d = d.getParentFile()) {
                if (new File(d, "idVendor").isFile()) {
                    sb.append("\n  USB device ").append(d.getName()).append(": ")
                        .append(readSysfsLine(d, "idVendor")).append(':').append(readSysfsLine(d, "idProduct"))
                        .append(" \"").append(readSysfsLine(d, "product")).append('"')
                        .append(", speed ").append(readSysfsLine(d, "speed"))
                        .append(", power/control ").append(readSysfsLine(d, "power/control"))
                        .append(", runtime ").append(readSysfsLine(d, "power/runtime_status"));
                    break;
                }
            }
        } catch (Exception e) {
            sb.append("\n  block device: unknown (").append(e.getMessage()).append(')');
        }
    }

    private static String readSysfsLine(File dir, String name) {
        try (BufferedReader r = new BufferedReader(new FileReader(new File(dir, name)))) {
            String line = r.readLine();
            return line != null ? line.trim() : "";
        } catch (Exception e) {
            return "?";
        }
    }

    /** The last {@code max} storage-related kernel log lines (dmesg, else logcat's kernel buffer). */
    private static java.util.List<String> kernelLogTail(int max) {
        java.util.List<String> lines = null;
        for (String[] cmd : new String[][]{{"dmesg"}, {"logcat", "-b", "kernel", "-d", "-t", "1000"}}) {
            try {
                Process p = Runtime.getRuntime().exec(cmd);
                ProcessLines out = readProcessLinesBounded(p, false, 3_000, cmd[0] + " (write fault)");
                if (out.exitCode == 0 && !out.lines.isEmpty()) {
                    lines = new java.util.ArrayList<>(out.lines);
                    break;
                }
            } catch (Exception ignored) {
                // try the next source
            }
        }
        java.util.ArrayDeque<String> tail = new java.util.ArrayDeque<>();
        if (lines != null) {
            for (String line : lines) {
                if (!KERNEL_STORAGE_LINE.matcher(line).find()) continue;
                if (tail.size() == max) tail.pollFirst();
                tail.addLast(line.trim());
            }
        }
        return new java.util.ArrayList<>(tail);
    }

    private void notifyWriteFault(StorageType type, WriteFault f) {
        int i = type == StorageType.USB ? 1 : 0;
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (writeFaultLock) {
            if (writeFaultNotifiedAtMs[i] != 0
                    && now - writeFaultNotifiedAtMs[i] < WRITE_FAULT_NOTIFY_GAP_MS) {
                return;  // this card was already reported within the hour
            }
            writeFaultNotifiedAtMs[i] = now;
        }
        boolean sd = type == StorageType.SD_CARD;
        try {
            JSONObject data = new JSONObject()
                .put("volume", type.name())
                .put("path", f.testDir.getAbsolutePath())
                .put("internalFreeBytes", getInternalFreeSpace());
            if (f.reason != null) data.put("reason", f.reason);
            com.overdrive.app.notifications.NotificationBus.get().publish(
                new com.overdrive.app.notifications.NotificationEvent(
                    "storage.write.error",
                    com.overdrive.app.notifications.NotificationEvent.Severity.WARN,
                    com.overdrive.app.server.Messages.get(sd
                            ? "notifications.storage_write_error_title_sd"
                            : "notifications.storage_write_error_title_usb"),
                    com.overdrive.app.server.Messages.get(sd
                            ? "notifications.storage_write_error_body_sd"
                            : "notifications.storage_write_error_body_usb"),
                    "storage-write-fault-" + (sd ? "sd" : "usb"),
                    "/storage.html",
                    data));
        } catch (Throwable t) {
            logDebug("Write-fault notification failed: " + t.getMessage());
        }
    }

    /** Same type and tag as the write-fault alert, which it replaces. */
    private void notifySdStuck(String title, String body) {
        try {
            com.overdrive.app.notifications.NotificationBus.get().publish(
                new com.overdrive.app.notifications.NotificationEvent(
                    "storage.write.error",
                    com.overdrive.app.notifications.NotificationEvent.Severity.WARN,
                    com.overdrive.app.server.Messages.get(title),
                    com.overdrive.app.server.Messages.get(body),
                    "storage-write-fault-sd",
                    "/storage.html",
                    new JSONObject().put("volume", StorageType.SD_CARD.name())));
        } catch (Throwable t) {
            logDebug("Stuck-card notification failed: " + t.getMessage());
        }
    }

    /**
     * Emit the canonical "<Category> using <type>: <path>" line. When the
     * resolved type doesn't match what the user configured (external volume
     * missing → fell back to internal), the line includes both so log
     * readers don't have to cross-reference the path against the directory
     * constants to detect a fallback.
     */
    private void logResolvedDir(String label, StorageType configured, ResolvedDir r) {
        if (r.resolved != configured) {
            logInfo(label + " configured=" + configured + " active=" + r.resolved
                + " (fallback): " + r.dir.getAbsolutePath());
        } else {
            logInfo(label + " using " + r.resolved + ": " + r.dir.getAbsolutePath());
        }
    }

    /**
     * Update active directories based on storage type selection.
     * Falls back to internal storage if the selected external volume is not
     * available. Per-category recording-active guard prevents files from
     * being split across volumes when the user changes storage mid-recording.
     */
    private void updateActiveDirectories() {
        // Idle gate: a RESOLVED-DIR CHANGE means the pool a category is
        // measured against changed, so the next idle tick must run a real
        // pass. Compare before/after and bump ONLY on an actual change
        // (audit finding, HIGH): the SD/USB watchdog's remount-FAILURE branch
        // calls this every 15s while a configured card stays missing — an
        // unconditional bump there kept the gate permanently dirty and
        // re-created the full-scan-every-tick incident for exactly the
        // parked-with-unmounted-card fleet the gate exists to protect.
        // Config-side scope changes that DON'T move a dir (e.g. selecting SD
        // while the card is absent flips fallback semantics with the active
        // dir still internal) are bumped by the storage-type setters
        // directly.
        //
        // KNOWN, ACCEPTED EDGE (audit): while a session is active, the
        // recordingActive/surveillanceActive guards below freeze the dir
        // swap, so a volume loss during the session produces no dir change
        // here and no bump. This delays only the IDLE gate, never cleanup
        // correctness, and is covered by independent signals: mid-session
        // the encoder-writing branch runs regardless of this gate; a normal
        // session end bumps via the final save hook; a crashed session's
        // next 15s watchdog tick re-resolves with the guard released and
        // the dir change bumps here; the hourly backstop bounds the rest.
        // Deliberately NOT fixed with an availability-bearing scope
        // signature: availability flaps on transient StatFs/probe hiccups
        // every 15s watchdog tick, which would keep the gate permanently
        // dirty — the repeated-scan incident this gate exists to prevent.
        File recBefore = recordingsDir, survBefore = surveillanceDir,
             tripsBefore = tripsDir, proxBefore = proximityDir;
        // Each per-category lock is taken briefly so a concurrent
        // ensureXxxSpace / sweep / wipe sees an atomic dir swap (not a
        // torn read where one volatile read returns the old dir and a
        // later read in the same call path returns the new one).
        // resolveActive reads internalXxxDir (immutable after init) plus
        // sdCardXxxDir / usbXxxDir / sdCardAvailable / usbAvailable. The
        // external dir + availability fields are NOT immutable — they are
        // (re)assigned/null-cleared by initSdCardDirectories/initUsbDirectories
        // and discoverVolumes on the remount paths. They are declared volatile
        // for cross-thread visibility; we hold the per-category lock here for
        // the assignment fence and so a reader taking the same lock (e.g.
        // reconcileRecordingOverride) sees the {availability, dir} pair
        // consistently rather than a torn mix.

        // Recordings directory
        synchronized (recordingsCleanupLock) {
            if (recordingActive.get()) {
                logDebug("Recording active - skipping recordings directory update");
            } else {
                ResolvedDir r = resolveActive(recordingsStorageType,
                    internalRecordingsDir, sdCardRecordingsDir, usbRecordingsDir, "recordings");
                recordingsDir = r.dir;
                logResolvedDir("Recordings", recordingsStorageType, r);
            }
        }

        // Surveillance directory
        synchronized (surveillanceCleanupLock) {
            if (surveillanceActive.get()) {
                logDebug("Surveillance active - skipping surveillance directory update");
            } else {
                ResolvedDir r = resolveActive(surveillanceStorageType,
                    internalSurveillanceDir, sdCardSurveillanceDir, usbSurveillanceDir, "surveillance");
                surveillanceDir = r.dir;
                logResolvedDir("Surveillance", surveillanceStorageType, r);
            }
        }

        // Proximity follows the RECORDINGS (ACC-ON) storage type. Proximity
        // recording is an ACC-ON feature (PROXIMITY_GUARD runs while the car is
        // on/armed), so it must honor the user's ACC-ON storage selection
        // (recordingsStorageType), NOT the ACC-OFF/surveillance one. Routing it
        // to surveillanceStorageType meant "ACC-ON storage = SD, ACC-OFF = INTERNAL"
        // silently put ACC-ON proximity clips on internal. NOTE: proximity has no
        // ENOSPC per-segment redirect of its own, so it resolves with the plain
        // mount-based resolveActive(recordingsStorageType) here (and a mount-based
        // active type below) rather than the recordings ENOSPC-aware path.
        synchronized (proximityCleanupLock) {
            if (!surveillanceActive.get()) {
                ResolvedDir r = resolveActive(recordingsStorageType,
                    internalProximityDir, sdCardProximityDir, usbProximityDir, "proximity");
                proximityDir = r.dir;
                // Proximity follows recordings silently — no log here, the
                // recordings line already conveyed the resolution.
            }
        }

        // Trips directory — trip telemetry files are small, no active guard
        synchronized (tripsCleanupLock) {
            ResolvedDir rTrips = resolveActive(tripsStorageType,
                internalTripsDir, sdCardTripsDir, usbTripsDir, "trips");
            tripsDir = rTrips.dir;
            logResolvedDir("Trips", tripsStorageType, rTrips);
        }

        // Idle gate: bump ONLY on an actual resolved-dir change (see the
        // comment at the top of this method). Path-based compare, not
        // identity: remount paths re-create the external dir Files with the
        // same path, which must not read as a change.
        if (!sameDirPath(recBefore, recordingsDir) || !sameDirPath(survBefore, surveillanceDir)
                || !sameDirPath(tripsBefore, tripsDir) || !sameDirPath(proxBefore, proximityDir)) {
            markStorageDirty();
        }
    }

    /** Null-safe absolute-path equality for resolved active dirs. */
    private static boolean sameDirPath(File a, File b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.getAbsolutePath().equals(b.getAbsolutePath());
    }
    
    /**
     * Load storage limits and storage type from config file.
     */
    private void loadConfig() {
        try {
            File configFile = new File(CONFIG_FILE);
            if (RemovableStorageFs.exists(configFile)) {
                BufferedReader reader = new BufferedReader(new FileReader(configFile));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
                reader.close();
                
                JSONObject config = new JSONObject(sb.toString());
                JSONObject storage = config.optJSONObject("storage");
                if (storage != null) {
                    recordingsLimitMb = storage.optLong("recordingsLimitMb", DEFAULT_RECORDINGS_LIMIT_MB);
                    surveillanceLimitMb = storage.optLong("surveillanceLimitMb", DEFAULT_SURVEILLANCE_LIMIT_MB);
                    proximityLimitMb = storage.optLong("proximityLimitMb", DEFAULT_PROXIMITY_LIMIT_MB);
                    tripsLimitMb = storage.optLong("tripsLimitMb", DEFAULT_TRIPS_LIMIT_MB);
                    
                    // Load storage type selection. The configured values are
                    // kept as-is so the watchdog still tries to mount what
                    // the user originally asked for; the runtime "active"
                    // type is reported via getActive*StorageType() and
                    // resolves to INTERNAL when the configured external
                    // volume isn't currently available.
                    recordingsStorageType   = parseStorageType(storage.optString("recordingsStorageType", "INTERNAL"));
                    surveillanceStorageType = parseStorageType(storage.optString("surveillanceStorageType", "INTERNAL"));
                    tripsStorageType        = parseStorageType(storage.optString("tripsStorageType", "INTERNAL"));

                    // Clamp to dynamic max — limit may have been persisted against
                    // a different volume (e.g., user swapped a 128GB SD for a 32GB
                    // one), so re-check against the current effective ceiling.
                    // BUT: if the configured external volume is simply UNMOUNTED at
                    // boot (not swapped), don't shrink the user's persisted limit down
                    // to internal's ceiling — that would silently lose their large
                    // external limit with no re-expansion on remount. Preserve the
                    // persisted intent (no cap while unmounted); runtime enforcement is
                    // already bounded to internal capacity by effectiveReapLimitBytes
                    // during the fallback. See loadTimeCeilingMb.
                    recordingsLimitMb = recordingsLimitMb == 0 ? 0 : Math.max(MIN_LIMIT_MB, Math.min(loadTimeCeilingMb(recordingsStorageType),   recordingsLimitMb));
                    surveillanceLimitMb = surveillanceLimitMb == 0 ? 0 : Math.max(MIN_LIMIT_MB, Math.min(loadTimeCeilingMb(surveillanceStorageType), surveillanceLimitMb));
                    proximityLimitMb = proximityLimitMb == 0 ? 0 : Math.max(MIN_LIMIT_MB, Math.min(loadTimeCeilingMb(recordingsStorageType), proximityLimitMb));  // proximity follows recordings (ACC-ON) volume
                    tripsLimitMb        = tripsLimitMb == 0 ? 0 : Math.max(MIN_LIMIT_MB, Math.min(loadTimeCeilingMb(tripsStorageType),        tripsLimitMb));
                    
                    logInfo("Loaded storage config: recordings=" + recordingsLimitMb + "MB (" + recordingsStorageType + 
                        "), surveillance=" + surveillanceLimitMb + "MB (" + surveillanceStorageType + 
                        "), trips=" + tripsLimitMb + "MB (" + tripsStorageType + ")");
                }
            }
        } catch (Exception e) {
            logWarn("Could not load storage config: " + e.getMessage());
        }
    }

    /**
     * Save storage limits and storage type to config file.
     *
     * <p>Synchronized: the HTTP layer uses a 32-thread pool, so
     * concurrent setters (setRecordingsLimitMb, setSurveillanceStorageType,
     * etc.) can race the read-modify-write cycle below. Without this lock
     * two writers could each read the file, mutate disjoint fields in their
     * own copy, and the second writer's full-file write would clobber the
     * first writer's changes.
     */
    public synchronized void saveConfig() {
        try {
            // Route the storage-section persist through UnifiedConfigManager so
            // there is ONE lock domain + ONE atomic writer over
            // /data/local/tmp/overdrive_config.json. The previous body did its
            // own read-modify-write guarded only by synchronized(this) (the
            // StorageManager monitor) and wrote with a plain truncating
            // FileWriter — a disjoint mutex from UCM's cross-process FileLock on
            // overdrive_config.json.lock + tmp+rename. The two schemes did not
            // exclude each other, so a concurrent UCM updateSection (same file)
            // could lost-update the storage limit, torn-read a half-truncated
            // file, or — worst — a SIGKILL/ACC-cut between the FileWriter
            // truncate and flush could wipe the ENTIRE config (the v23→v24 wipe
            // vector UCM was hardened against). updateSection does
            // loadConfigFresh + FileLock + atomic tmp+rename + .bak self-heal,
            // and (in the daemon, UID 2000) writes locally. It also refreshes
            // the UCM cache, so the old explicit forceReload() is now redundant.
            // Stay synchronized so the in-memory fields are read consistently
            // while assembling the JSON.
            JSONObject storage = new JSONObject();
            storage.put("recordingsLimitMb", recordingsLimitMb);
            storage.put("surveillanceLimitMb", surveillanceLimitMb);
            storage.put("proximityLimitMb", proximityLimitMb);
            storage.put("tripsLimitMb", tripsLimitMb);
            storage.put("recordingsStorageType", recordingsStorageType.name());
            storage.put("surveillanceStorageType", surveillanceStorageType.name());
            storage.put("tripsStorageType", tripsStorageType.name());

            boolean ok = com.overdrive.app.config.UnifiedConfigManager.updateSection("storage", storage);
            if (!ok) {
                logError("Could not save storage config: UnifiedConfigManager.updateSection(\"storage\") failed");
                return;
            }

            logInfo("Saved storage config: recordings=" + recordingsLimitMb + "MB (" + recordingsStorageType +
                "), surveillance=" + surveillanceLimitMb + "MB (" + surveillanceStorageType +
                "), trips=" + tripsLimitMb + "MB (" + tripsStorageType + ")");
        } catch (Exception e) {
            logError("Could not save storage config: " + e.getMessage());
        }
    }
    
    // ==================== Directory Getters ====================
    
    public File getRecordingsDir() {
        return recordingsDir;
    }

    /**
     * Resolve the configured recordings volume live instead of reading the
     * cached {@link #recordingsDir}. The cached field is intentionally frozen
     * while a recording is active so cleanup and directory migration cannot
     * move an in-flight session. That also means it can remain on the old
     * internal fallback after the configured SD card has mounted, which is
     * wrong for independent writers such as instant-replay exports and for a
     * new recorder session that has no explicit output-dir override.
     */
    public File getLiveRecordingsDir() {
        // No recordingsCleanupLock: the recorder start must never wait behind a cleanup walk,
        // and the inputs are volatile (same as getLiveSurveillanceDirUnlocked).
        return resolveActive(recordingsStorageType,
            internalRecordingsDir, sdCardRecordingsDir, usbRecordingsDir, "recordings").dir;
    }

    /**
     * Live recordings directory with a mount-liveness check. The availability
     * flag can lag a just-removed card until the volume watchdog runs; do not
     * hand a fresh writer a stale removable-volume path during that window.
     * Normal configured-volume fallback semantics remain unchanged.
     */
    /** The recordings folder on the volume holding {@code file} (SD card, USB or internal); null if unknown. */
    public File recordingsDirOnVolumeOf(File file) {
        StorageType type = externalVolumeOf(file);
        if (type == StorageType.SD_CARD) return sdCardRecordingsDir;
        if (type == StorageType.USB) return usbRecordingsDir;
        return internalRecordingsDir;
    }

    /** Volume holding {@code file}. */
    public StorageType volumeTypeOf(File file) {
        StorageType type = externalVolumeOf(file);
        return type != null ? type : StorageType.INTERNAL;
    }

    /**
     * True when {@code dir} can take a new file now: reachable and writable, its volume not
     * write-faulted, and, when it is the configured recordings volume, not in the unmount fallback.
     */
    public boolean isRecordingsDirReady(File dir) {
        if (dir == null) return false;
        StorageType type = volumeTypeOf(dir);
        if (type != StorageType.INTERNAL && isWriteFaulted(type)) return false;
        if (type == recordingsStorageType && volumeTypeOf(getLiveRecordingsDir()) != type) return false;
        try {
            return RemovableStorageFs.isDirectory(dir)
                && RemovableStorageFs.statFsTotalBytes(dir.getAbsolutePath()) > 0
                && RemovableStorageFs.canWrite(dir);
        } catch (Throwable t) {
            return false;
        }
    }

    /** True when the volume holding {@code file} is latched as refusing writes. */
    public boolean isWriteFaultedVolumeOf(File file) {
        StorageType type = externalVolumeOf(file);
        return type != null && isWriteFaulted(type);
    }

    public File getLiveRecordingsDirIfMounted() {
        File live = getLiveRecordingsDir();
        StorageType volume = externalVolumeOf(live);
        if (volume == null) return live;
        String root = (volume == StorageType.SD_CARD) ? sdCardPath : usbPath;
        if (root != null && isPathLikelyMounted(root)) return live;
        File internal = internalRecordingsDir;
        logWarn("Recordings restart: " + volume + " at " + root + " is not reachable — using "
            + (internal != null ? internal.getAbsolutePath() : "the live dir"));
        return (internal != null) ? internal : live;
    }
    
    public File getSurveillanceDir() {
        return surveillanceDir;
    }

    /**
     * Resolve the surveillance directory LIVE, on demand, bypassing the
     * {@code surveillanceActive} freeze that gates the volatile
     * {@link #surveillanceDir} field.
     *
     * <p><b>Why this exists.</b> {@code surveillanceDir} has exactly one writer
     * — {@link #updateActiveDirectories()} — and that writer SKIPS the
     * surveillance branch whenever {@code surveillanceActive.get()==true}. So
     * once an arm session latches active, the field is frozen at whatever it
     * resolved to before {@code enable()}. If the configured external volume
     * mount lands AFTER the bounded {@link #waitForConfiguredExternalMount}
     * window (the 4-15s slow-mount tail), the field stays pinned to the
     * internal fallback for the whole session and the per-trigger refresh in
     * {@link com.overdrive.app.surveillance.SurveillanceEngineGpu} reads the
     * same stale internal path — defeating the first-event-on-SD intent.
     *
     * <p>This mirrors the watchdog's recordings push (audit R5), which already
     * resolves the canonical SD path DIRECTLY rather than reading the frozen
     * field, precisely because the field doesn't move while active.
     *
     * <p><b>Safe to call per trigger.</b> The engine resolves this ONCE while
     * {@code recording==false} (Site A / Site B guards), so an in-flight clip
     * can never be split across volumes. {@link #resolveActive} returns the
     * internal fallback whenever the configured external is genuinely
     * unavailable, so the live resolve is no worse than the frozen field when
     * the card is absent. Held under {@code surveillanceCleanupLock} for a
     * consistent {availability, dir} read against {@code updateActiveDirectories}.
     *
     * @return the live surveillance directory for the configured volume, or the
     *         internal fallback when the external volume isn't available
     */
    public File getLiveSurveillanceDir() {
        synchronized (surveillanceCleanupLock) {
            ResolvedDir r = resolveActive(surveillanceStorageType,
                internalSurveillanceDir, sdCardSurveillanceDir, usbSurveillanceDir, "surveillance");
            return r.dir;
        }
    }

    /**
     * {@link #getLiveSurveillanceDir()} without {@code surveillanceCleanupLock}. Its inputs are
     * volatile and written under {@code mountLock}, so the lock only adds a wait behind cleanup walks.
     */
    public File getLiveSurveillanceDirUnlocked() {
        return resolveActive(surveillanceStorageType,
            internalSurveillanceDir, sdCardSurveillanceDir, usbSurveillanceDir, "surveillance").dir;
    }

    public File getInternalSurveillanceDir() {
        return internalSurveillanceDir;
    }

    /** Cheap predicate, also used BEFORE queuing the metadata/timeline barrier. */
    public boolean isSurveillanceSdFallbackSegment(File mp4) {
        return isSdFallbackClip(mp4, "surveillance");
    }

    // Finalized clip names are category-gated before either queued fallback
    // recovery or the periodic older-internal scan can rehome them.
    static String rehomeCategoryForClipName(String name) {
        if (name == null || !name.endsWith(".mp4")) return null;
        if (name.startsWith("event_")) return "surveillance";
        if (name.startsWith("proximity_")) return "proximity";
        if (name.startsWith("cam") || name.startsWith("dvr_")
                || name.startsWith("replay_")) return "recordings";
        return null;
    }

    static boolean isRehomeClipName(String name) {
        return rehomeCategoryForClipName(name) != null;
    }

    static boolean isMigratableClipName(String category, String name) {
        return category != null && category.equals(rehomeCategoryForClipName(name));
    }

    static boolean isSettledInternalSdFallbackClip(String category, String name,
                                                   long modifiedAt, long now) {
        return isMigratableClipName(category, name)
                && modifiedAt > 0L && now - modifiedAt >= CLIP_REHOME_SETTLE_MS;
    }

    static long rehomeMaxWaitMs(String category) {
        return "surveillance".equals(category)
                ? SURV_REHOME_MAX_WAIT_MS : CLIP_REHOME_MAX_WAIT_MS;
    }

    static boolean shouldWaitForClipWriter(String category) {
        return !"surveillance".equals(category);
    }

    static boolean canRecoverRetainedCategory(File sdDirectory) {
        return sdDirectory != null;
    }

    static boolean shouldDiscardPendingRehomeMarker(
            boolean published, boolean matchingTwin, StorageType storageType) {
        return !published && !matchingTwin && storageType != StorageType.SD_CARD;
    }

    private String rehomeCategoryForSource(File source) {
        if (source == null || source.getParentFile() == null) return null;
        String category = rehomeCategoryForClipName(source.getName());
        return category != null && isInternalClipDirectory(category, source.getParentFile())
                ? category : null;
    }

    /** All registered category roots, restricted to internal storage. */
    private List<File> internalClipDirsForCategory(String category) {
        List<File> candidates;
        switch (category) {
            case "recordings":
                candidates = new ArrayList<>(getAllRecordingsDirs());
                break;
            case "surveillance":
                candidates = new ArrayList<>(getAllSurveillanceDirs());
                break;
            case "proximity":
                candidates = new ArrayList<>(getAllProximityDirs());
                break;
            default:
                return new ArrayList<>();
        }
        return internalScopedDirs(candidates);
    }

    private boolean isInternalClipDirectory(String category, File directory) {
        return directory != null && containsPath(internalClipDirsForCategory(category), directory);
    }

    private File sdCardDirForCategory(String category) {
        switch (category) {
            case "recordings": return sdCardRecordingsDir;
            case "surveillance": return sdCardSurveillanceDir;
            case "proximity": return sdCardProximityDir;
            default: return null;
        }
    }

    private StorageType storageTypeForCategory(String category) {
        return "surveillance".equals(category) ? surveillanceStorageType : recordingsStorageType;
    }

    private boolean isSdFallbackClip(File source, String category) {
        return !com.overdrive.app.camera.DiLink100Platform.isByd100f()
                && category != null && category.equals(rehomeCategoryForSource(source))
                && storageTypeForCategory(category) == StorageType.SD_CARD
                && source.isFile() && source.length() > 0L;
    }

    /** Only a durable, published marker authorizes hiding an internal index row.
     * This static check does NOT construct StorageManager inside RecordingsIndex. */
    public static boolean hasPublishedSurveillanceMarker(File source) {
        if (source == null || !isRehomeClipName(source.getName())) return false;
        // Markers live only beside internal fallback clips: skip the lookup for card files.
        StorageManager existing = instance;
        if (existing != null && existing.rehomeCategoryForSource(source) == null) return false;
        SurveillanceMarker marker = readSurveillanceMarker(source);
        return marker != null && marker.published && sameSurveillanceSource(source, marker);
    }

    public boolean isPublishedSurveillanceInternalCopy(File source) {
        return isPublishedSdFallbackInternalCopy(source, "surveillance");
    }

    /** A marker AND matching physical twin are required; name matches alone mean nothing. */
    private boolean isPublishedSdFallbackInternalCopy(File source, String category) {
        File sd = sdCardDirForCategory(category);
        return source != null && sd != null
                && isInternalClipDirectory(category, source.getParentFile())
                && hasPublishedSurveillanceMarker(source)
                && matchesPublishedSurveillanceCopy(source, new File(sd, source.getName()));
    }

    // FAT32 rounds stored mtime to 2-second increments; exFAT has 10-ms precision.
    // Require equal bytes and a close timestamp, never a filename-only twin.
    private static final long SURV_REHOME_MTIME_TOLERANCE_MS = 2_000L;

    static boolean matchesPublishedSurveillanceCopy(File source, File destination) {
        if (source == null || destination == null || !isRehomeClipName(source.getName())
                || !source.isFile() || !destination.isFile()
                || source.length() <= 0L || source.length() != destination.length()) return false;
        long sourceTime = source.lastModified();
        long destinationTime = destination.lastModified();
        return sourceTime > 0L && destinationTime > 0L
                && Math.abs(sourceTime - destinationTime) <= SURV_REHOME_MTIME_TOLERANCE_MS;
    }

    /** Marker lifetime is independent of the .surv-rehome- staging sweep. */
    private static File surveillanceRetentionMarker(File source) {
        return new File(source.getParentFile(), ".surv-retained-" + source.getName() + ".marker");
    }

    private static final class SurveillanceMarker {
        final boolean published;
        final long size;
        final long modified;
        final long markedAt;
        SurveillanceMarker(boolean published, long size, long modified, long markedAt) {
            this.published = published;
            this.size = size;
            this.modified = modified;
            this.markedAt = markedAt;
        }
    }

    private static boolean sameSurveillanceSource(File source, SurveillanceMarker marker) {
        return source != null && isRehomeClipName(source.getName()) && source.isFile()
                && source.length() > 0L && source.length() == marker.size
                && source.lastModified() == marker.modified;
    }

    /** Invalid, partial or legacy empty markers never hide a recording. */
    private static SurveillanceMarker readSurveillanceMarker(File source) {
        if (source == null || source.getParentFile() == null
                || !isRehomeClipName(source.getName())) return null;
        File marker = surveillanceRetentionMarker(source);
        if (!marker.isFile() || marker.length() < 4L || marker.length() > 128L) return null;
        try {
            String[] parts = new String(java.nio.file.Files.readAllBytes(marker.toPath()),
                    java.nio.charset.StandardCharsets.US_ASCII).trim().split(" ");
            if (parts.length != 3 || !("published".equals(parts[0])
                    || "pending".equals(parts[0]))) return null;
            long size = Long.parseLong(parts[1]);
            long modified = Long.parseLong(parts[2]);
            if (size <= 0L || modified <= 0L) return null;
            return new SurveillanceMarker("published".equals(parts[0]), size, modified,
                    marker.lastModified());
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Same-volume atomic replacement: a crash cannot expose a half-written
     * 'published' marker. 'pending' must precede publishing the MP4. */
    private static void writeSurveillanceMarker(File source, boolean published, long markedAt)
            throws java.io.IOException {
        File marker = surveillanceRetentionMarker(source);
        java.nio.file.Path temporary = java.nio.file.Files.createTempFile(
                source.getParentFile().toPath(), ".surv-marker-", ".tmp");
        try {
            String record = (published ? "published " : "pending ") + source.length()
                    + " " + source.lastModified() + "\n";
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(temporary.toFile())) {
                out.write(record.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                out.getChannel().force(true);
            }
            try {
                java.nio.file.Files.move(temporary, marker.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                // Some emulated internal volumes omit the NIO atomic flag,
                // although same-directory rename still replaces in one step.
                java.nio.file.Files.move(temporary, marker.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            if (markedAt > 0L && !marker.setLastModified(markedAt)) {
                throw new java.io.IOException("cannot retain marker clock: " + marker);
            }
        } finally {
            java.nio.file.Files.deleteIfExists(temporary);
        }
    }

    private boolean isSafeKeepProtectedClipSource(File source, String category) {
        try {
            java.util.Set<String> kept = com.overdrive.app.safekeep.SafeKeep.retainedAmong(
                    java.util.Collections.singletonList(source),
                    scopedLimitBytesForCategory(category));
            return !source.exists()
                    || com.overdrive.app.safekeep.SafeKeep.isLockedForEmergency(source)
                    || com.overdrive.app.safekeep.SafeKeep.isWaitingToUpload(source)
                    || kept.contains(source.getAbsolutePath());
        } catch (Throwable t) {
            // Unknown SafeKeep state must not cost anyone their kept evidence.
            logWarn("SD clip rehome: SafeKeep protection unavailable: " + t.getMessage());
            return true;
        }
    }

    private void startSurveillanceFallbackWorker() {
        // DiLink 100 exposes the card via MediaStore, not writable File paths.
        if (com.overdrive.app.camera.DiLink100Platform.isByd100f()) return;
        if (surveillanceFallbackWorkerStarted.compareAndSet(false, true)) {
            try {
                surveillanceFallbackWorker.scheduleWithFixedDelay(() -> {
                    retrySurveillanceFallbacks();
                    try {
                        rehomeOlderInternalTrips(System.currentTimeMillis());
                    } catch (Throwable t) {
                        logWarn("SD trip rehome pass failed: " + t.getMessage());
                    }
                }, 5L, 20L, TimeUnit.SECONDS);
            } catch (java.util.concurrent.RejectedExecutionException e) {
                surveillanceFallbackWorkerStarted.set(false);
            }
        }
    }

    /** The marker goes with its clip: without a card nothing else would remove it. */
    private void dropRehomeMarker(File clip) {
        if (rehomeCategoryForSource(clip) != null) surveillanceRetentionMarker(clip).delete();
    }

    /** Only called after encoder close and both metadata queues have drained. */
    public void queueFinalizedSurveillanceFallback(File mp4) {
        queueFinalizedSdFallback(mp4, "surveillance");
    }

    /** Called by onFileSaved for newly finalized non-Sentry fallback clips. */
    public void queueFinalizedSdFallbackClip(File mp4) {
        if (com.overdrive.app.camera.DiLink100Platform.isByd100f()) return;
        String category = rehomeCategoryForSource(mp4);
        if (category == null || "surveillance".equals(category)) return;
        queueFinalizedSdFallback(mp4, category);
    }

    private void queueFinalizedSdFallback(File mp4, String category) {
        if (!isSdFallbackClip(mp4, category)) return;
        if (isPublishedSdFallbackInternalCopy(mp4, category)) return;
        String path = mp4.getAbsolutePath();
        if (retainedSurveillanceSources.containsKey(path)) return;
        if (!pendingSurveillanceFallbacks.containsKey(path)
                && pendingSurveillanceFallbacks.size() >= SURV_REHOME_MAX_QUEUE) {
            logWarn("SD clip rehome queue full; keeping " + mp4.getName() + " on internal");
            return;
        }
        if (!pendingSurveillanceFallbacks.containsKey(path)) {
            // Queue intent is durable too: a daemon killed before the card
            // remounts can resume from this marker on its next launch.
            try {
                SurveillanceMarker marker = readSurveillanceMarker(mp4);
                if (marker == null || !sameSurveillanceSource(mp4, marker))
                    writeSurveillanceMarker(mp4, false, System.currentTimeMillis());
            } catch (java.io.IOException e) {
                logWarn("SD fallback: queue marker unavailable, keeping original: " + e.getMessage());
                return;
            }
            if (pendingSurveillanceFallbacks.putIfAbsent(path,
                    android.os.SystemClock.elapsedRealtime()) == null)
                logInfo("SD fallback clip queued for " + category + ": " + path);
        }
        startSurveillanceFallbackWorker();
    }

    private enum RehomeOutcome { COMPLETE, RETRY, DROP }

    /**
     * Clips still on internal from before SD was chosen, or whose wait for the card ran out. Each gets one try per
     * run, newest first, while nothing is being recorded and the card has room.
     */
    private void queueOlderInternalClips(long now) {
        long tick = android.os.SystemClock.elapsedRealtime();
        if (tick - lastOlderClipScanMs < 60_000L) return;
        lastOlderClipScanMs = tick;
        if (!sdCardAvailable || sdCardPath == null || isWriteFaulted(StorageType.SD_CARD)
                || pendingSurveillanceFallbacks.size() >= OLDER_CLIPS_AT_ONCE || isAnyClipEncoderWriting()
                || !hasRoomForOlderClips(getSdCardFreeSpace(), getSdCardTotalSpace())) return;
        for (String category : new String[]{"surveillance", "recordings", "proximity"}) {
            if (storageTypeForCategory(category) != StorageType.SD_CARD) continue;
            List<File> files = new ArrayList<>();
            for (File dir : internalClipDirsForCategory(category)) {
                File[] found = dir.listFiles((d, name) -> isMigratableClipName(category, name));
                if (found != null) Collections.addAll(files, found);
            }
            files.sort(Comparator.comparing(File::getName).reversed());
            for (File file : files) {
                if (pendingSurveillanceFallbacks.size() >= OLDER_CLIPS_AT_ONCE) return;
                String path = file.getAbsolutePath();
                if (olderClipsTried.contains(path)
                        || !isSettledInternalSdFallbackClip(category, file.getName(), file.lastModified(), now)
                        || isSafeKeepProtectedClipSource(file, category)) continue;
                olderClipsTried.add(path);
                queueFinalizedSdFallback(file, category);
            }
        }
    }

    /** A card that fills up loses its oldest clips first, and these would be the oldest: only with plenty of room. */
    static boolean hasRoomForOlderClips(long freeBytes, long totalBytes) {
        return totalBytes > 0L && freeBytes >= 3L * physicalFreeEmergencyFloorBytes(totalBytes);
    }

    /** Rebuild only from persistent marker files, NOT every internal MP4.
     * A pending marker denotes a crash during publish; only a matching twin
     * can promote it. An unmarked same-named SD file is never a twin. */
    private void recoverRetainedSurveillanceSources(long now) {
        if (now - lastSurveillanceRetainedScanMs < 60_000L) return;
        lastSurveillanceRetainedScanMs = now;
        for (String category : new String[]{"surveillance", "recordings", "proximity"}) {
            File sd = sdCardDirForCategory(category);
            if (!canRecoverRetainedCategory(sd)) continue;
            for (File dir : internalClipDirsForCategory(category)) {
                if (dir == null || !dir.isDirectory()) continue;
                File[] markers = dir.listFiles((parent, name) ->
                        name.startsWith(".surv-retained-") && name.endsWith(".mp4.marker"));
                if (markers == null) continue;
                for (File markerFile : markers) {
                    String name = markerFile.getName();
                    File source = new File(dir, name.substring(".surv-retained-".length(),
                            name.length() - ".marker".length()));
                    String path = source.getAbsolutePath();
                    String sourceCategory = rehomeCategoryForSource(source);
                    if (sourceCategory == null) {
                        markerFile.delete();
                        retainedSurveillanceSources.remove(path);
                        continue;
                    }
                    // A shared root may be visited for more than one category. Leave
                    // another category's marker for its own pass.
                    if (!category.equals(sourceCategory)) continue;

                    SurveillanceMarker marker = readSurveillanceMarker(source);
                    if (marker == null || !sameSurveillanceSource(source, marker)) {
                        // An invalid marker, or a new clip reusing the filename, must
                        // never suppress its index row or authorize its deletion.
                        markerFile.delete();
                        retainedSurveillanceSources.remove(path);
                        continue;
                    }
                    File destination = new File(sd, source.getName());
                    boolean twinPresent = matchesPublishedSurveillanceCopy(source, destination);
                    // A changed storage setting must not discard a publish that already
                    // reached the card; only an un-copied pending request is abandoned.
                    if (shouldDiscardPendingRehomeMarker(
                            marker.published, twinPresent, storageTypeForCategory(category))) {
                        markerFile.delete();
                        pendingSurveillanceFallbacks.remove(path);
                        continue;
                    }
                    if (!marker.published) {
                        if (!twinPresent) {
                            // Durable pending intent: resume only within this category's
                            // retry window. Never treat an absent SD as a lost clip.
                            long age = Math.max(0L, now - marker.markedAt);
                            if (age >= rehomeMaxWaitMs(category)) {
                                markerFile.delete();
                                pendingSurveillanceFallbacks.remove(path);
                            } else if (pendingSurveillanceFallbacks.size() < SURV_REHOME_MAX_QUEUE) {
                                pendingSurveillanceFallbacks.putIfAbsent(path,
                                        android.os.SystemClock.elapsedRealtime() - age);
                            }
                            continue;
                        }
                        try {
                            // A pending intent may be several days old: start the
                            // retention clock at recovery of the successful publish.
                            writeSurveillanceMarker(source, true, now);
                        } catch (java.io.IOException e) {
                            logWarn("SD rehome: could not finalize marker: " + e.getMessage());
                            continue;
                        }
                    }
                    long markedAt = marker.published && marker.markedAt > 0L ? marker.markedAt : now;
                    retainedSurveillanceSources.putIfAbsent(path, new RetainedSurveillanceSource(
                            category, destination, clipSidecars(source, category),
                            markedAt + SURV_REHOME_RETAIN_MS));
                    // Rebuild the SD index row if a daemon died before its transition.
                    // The destination may legitimately have been deleted on the card;
                    // the retention pass will handle that once the mount is verified.
                    if (twinPresent) try {
                        com.overdrive.app.server.RecordingsIndex idx =
                                com.overdrive.app.server.RecordingsIndex.getInstance();
                        if (idx.upsert(destination)) idx.removeByPath(path);
                    } catch (Throwable t) {
                        logWarn("SD rehome: index recovery deferred: " + t.getMessage());
                    }
                }
            }
        }
    }

    /** Remove retained originals at grace expiry, or sooner when a writable,
     * mounted SD confirms the published copy was removed by user/retention.
     * Never infer deletion from a temporarily unmounted card. */
    private void reapRetainedSurveillanceSources(long now) {
        for (java.util.Map.Entry<String, RetainedSurveillanceSource> item
                : retainedSurveillanceSources.entrySet()) {
            RetainedSurveillanceSource retained = item.getValue();
            File source = new File(item.getKey());
            SurveillanceMarker marker = readSurveillanceMarker(source);
            if (marker != null && marker.published && !source.exists()) {
                // Previous tick removed the MP4 but one sidecar resisted.
                // Keep retrying the sidecars before discarding its marker.
                boolean allRemoved = true;
                for (File sidecar : retained.sidecars) {
                    if (sidecar.exists() && !sidecar.delete()) allRemoved = false;
                }
                if (allRemoved) {
                    surveillanceRetentionMarker(source).delete();
                    retainedSurveillanceSources.remove(item.getKey(), retained);
                }
                continue;
            }
            if (marker == null || !marker.published || !sameSurveillanceSource(source, marker)) {
                // A new clip reused the filename; it is never our retained copy.
                surveillanceRetentionMarker(source).delete();
                retainedSurveillanceSources.remove(item.getKey(), retained);
                continue;
            }
            File destination = retained.destination;
            if (!sdCardAvailable || sdCardPath == null
                    || destination.getParentFile() == null
                    || !destination.getParentFile().isDirectory()) continue;
            boolean twinPresent = matchesPublishedSurveillanceCopy(source, destination);
            boolean destinationGone = !destination.exists();
            if (!destinationGone && !twinPresent) continue;
            if (twinPresent && now < retained.eligibleAtMs) continue;
            // The 'gone' case requires an actual writable mount probe, not
            // stale sdCardAvailable (false absence when vold unmounts the card).
            if (destinationGone && (!destination.getParentFile().canRead()
                    || destination.getParentFile().list() == null
                    || !Boolean.TRUE.equals(isMountWritableBounded(StorageType.SD_CARD))))
                continue;
            if ((shouldWaitForClipWriter(retained.category) && isAnyClipEncoderWriting())
                    || isSafeKeepProtectedClipSource(source, retained.category)) continue;
            boolean sourceRemoved = false;
            synchronized (lockForCategory(retained.category)) {
                if (!sameSurveillanceSource(source, marker)
                        || !sdCardAvailable || !hasPublishedSurveillanceMarker(source)
                        || (twinPresent && !matchesPublishedSurveillanceCopy(source, destination))
                        || (destinationGone && destination.exists())
                        || (shouldWaitForClipWriter(retained.category) && isAnyClipEncoderWriting())
                        || isSafeKeepProtectedClipSource(source, retained.category)) continue;
                if (!source.delete()) continue;
                sourceRemoved = true;
                boolean allRemoved = true;
                for (File sidecar : retained.sidecars) {
                    if (sidecar.exists() && !sidecar.delete()) allRemoved = false;
                }
                if (allRemoved) {
                    retainedSurveillanceSources.remove(item.getKey(), retained);
                    surveillanceRetentionMarker(source).delete();
                }
                markStorageDirty(source);
                markStorageDirty(destination);
            }
            if (sourceRemoved) {
                try {
                    com.overdrive.app.server.RecordingsIndex idx =
                            com.overdrive.app.server.RecordingsIndex.getInstance();
                    idx.removeByPath(source.getAbsolutePath());
                    if (destinationGone) idx.removeByPath(destination.getAbsolutePath());
                } catch (Throwable t) {
                    logWarn("SD rehome: index removal deferred: " + t.getMessage());
                }
            }
        }
    }

    /** Protect only the promised 30-minute upload/photo grace. The emergency
     * physical-space reaper can reclaim expired internal twins, like any clip. */
    private boolean isSurveillanceRehomeGraceProtected(File file) {
        return isSdRehomeGraceProtected(file, "surveillance");
    }

    private boolean isSdRehomeGraceProtected(File file, String category) {
        if (file == null || category == null
                || !isInternalClipDirectory(category, file.getParentFile())) return false;
        RetainedSurveillanceSource retained = retainedSurveillanceSources.get(file.getAbsolutePath());
        if (retained != null) return System.currentTimeMillis() < retained.eligibleAtMs;
        SurveillanceMarker marker = readSurveillanceMarker(file);
        return marker != null && marker.published && sameSurveillanceSource(file, marker)
                && System.currentTimeMillis() < marker.markedAt + SURV_REHOME_RETAIN_MS;
    }

    /** One success or at most four failures per tick, round-robin. An invalid
     * or colliding clip is dropped; a missing SD never costs the only copy. */
    private void retrySurveillanceFallbacks() {
        try {
            long wallNow = System.currentTimeMillis();
            recoverRetainedSurveillanceSources(wallNow);
            reapRetainedSurveillanceSources(wallNow);
            queueOlderInternalClips(wallNow);
            long now = android.os.SystemClock.elapsedRealtime();
            for (java.util.Map.Entry<String, Long> item : pendingSurveillanceFallbacks.entrySet()) {
                String path = item.getKey();
                File source = new File(path);
                String category = rehomeCategoryForSource(source);
                if (!source.isFile() || category == null
                        || now - item.getValue() >= rehomeMaxWaitMs(category)
                        || !isSdFallbackClip(source, category)) {
                    pendingSurveillanceFallbacks.remove(path, item.getValue());
                    publishedSurveillanceFallbacks.remove(path);
                    if (!retainedSurveillanceSources.containsKey(path)) {
                        SurveillanceMarker marker = readSurveillanceMarker(source);
                        if (marker != null && !marker.published)
                            surveillanceRetentionMarker(source).delete();
                    }
                }
            }
            if (pendingSurveillanceFallbacks.isEmpty()) return;
            // Decided before the card is probed: during a drive nothing but Sentry clips may move.
            boolean writerBusy = isAnyClipEncoderWriting();
            List<String> paths = new ArrayList<>();
            for (java.util.Map.Entry<String, Long> item : pendingSurveillanceFallbacks.entrySet()) {
                String category = rehomeCategoryForSource(new File(item.getKey()));
                if (category != null && (!shouldWaitForClipWriter(category)
                        || !writerBusy && now - item.getValue() >= CLIP_REHOME_SETTLE_MS)) {
                    paths.add(item.getKey());
                }
            }
            if (paths.isEmpty()) return;
            if (!sdCardAvailable || sdCardPath == null || isWriteFaulted(StorageType.SD_CARD)
                    || !Boolean.TRUE.equals(isMountWritableBounded(StorageType.SD_CARD))) return;
            Collections.sort(paths);
            int cursor = Collections.binarySearch(paths, lastSurveillanceFallbackAttempt);
            int start = cursor >= 0 ? cursor + 1 : -cursor - 1;
            for (int i = 0; i < Math.min(4, paths.size()); i++) {
                String path = paths.get((start + i) % paths.size());
                File source = new File(path);
                String category = rehomeCategoryForSource(source);
                lastSurveillanceFallbackAttempt = path;
                if (category == null) continue;
                File target = sdCardDirForCategory(category);
                if (target == null) continue;
                RehomeOutcome outcome = rehomeFinalizedSdFallback(source, target, category);
                if (outcome != RehomeOutcome.RETRY) {
                    pendingSurveillanceFallbacks.remove(path);
                    publishedSurveillanceFallbacks.remove(path);
                    if (outcome == RehomeOutcome.DROP)
                        surveillanceRetentionMarker(source).delete();
                }
                if (outcome == RehomeOutcome.COMPLETE) break;
            }
        } catch (Throwable t) {
            logWarn("SD fallback rehome worker failed; originals kept: " + t.getMessage());
        }
    }

    private static final class RehomeStaging {
        final File source;
        final File destination;
        final File temporary;
        final long length;
        final long modified;
        RehomeStaging(File source, File destination, File temporary) {
            this.source = source;
            this.destination = destination;
            this.temporary = temporary;
            this.length = source.length();
            this.modified = source.lastModified();
        }
    }

    /** Copy and fsync outside the category lock. It covers only final publishes
     * and the index transition; the MP4 is published last. */
    private RehomeOutcome rehomeFinalizedSdFallback(File source, File destinationDir,
                                                       String category) {
        if (!isSdFallbackClip(source, category)) return RehomeOutcome.DROP;
        // SafeKeep's user locks AND retained upload pins are authoritative.
        // Do not copy, publish or remove the index entry for kept evidence.
        if (isSafeKeepProtectedClipSource(source, category)) return RehomeOutcome.RETRY;
        String sourcePath = source.getAbsolutePath();
        File destination = new File(destinationDir, source.getName());
        String previouslyPublished = publishedSurveillanceFallbacks.get(sourcePath);
        SurveillanceMarker marker = readSurveillanceMarker(source);
        if (previouslyPublished == null && marker != null
                && sameSurveillanceSource(source, marker)
                && matchesPublishedSurveillanceCopy(source, destination)) {
            // A previous worker/process may have died after the final rename.
            // Resume the index transition; never overwrite an existing twin.
            previouslyPublished = destination.getAbsolutePath();
            publishedSurveillanceFallbacks.put(sourcePath, previouslyPublished);
        }
        if (previouslyPublished != null && (!destination.getAbsolutePath().equals(previouslyPublished)
                || !destination.isFile() || destination.length() != source.length())) {
            logWarn("SD rehome published path changed; keeping original: " + source);
            return RehomeOutcome.DROP;
        }
        List<File> companions = clipSidecars(source, category);
        List<RehomeStaging> staged = new ArrayList<>();
        List<File> installed = new ArrayList<>();
        try {
            if (previouslyPublished == null) {
                List<File> media = new ArrayList<>(companions);
                media.add(source); // Publish the MP4 last; readers never see an incomplete clip.
                long totalBytes = 0L;
                for (File file : media) {
                    File target = new File(destinationDir, file.getName());
                    if (target.exists()) {
                        logWarn("SD rehome name collision; keeping internal: " + target);
                        return RehomeOutcome.DROP;
                    }
                    totalBytes += file.length();
                }
                if (getSdCardFreeSpace() < totalBytes + 100L * 1024 * 1024)
                    return RehomeOutcome.RETRY;
                if (!destinationDir.isDirectory() && !destinationDir.mkdirs())
                    return RehomeOutcome.RETRY;
                for (File file : media) {
                    File target = new File(destinationDir, file.getName());
                    File temporary = stageSurveillanceMigrationFile(
                            file, destinationDir, () -> !shouldWaitForClipWriter(category)
                                    || !isAnyClipEncoderWriting());
                    staged.add(new RehomeStaging(file, target, temporary));
                }
            }
            synchronized (lockForCategory(category)) {
                if (!isSdFallbackClip(source, category) || !sdCardAvailable
                        || isWriteFaulted(StorageType.SD_CARD)
                        || !samePath(destinationDir, sdCardDirForCategory(category))
                        || !source.isFile()
                        || (shouldWaitForClipWriter(category) && isAnyClipEncoderWriting())
                        || isSafeKeepProtectedClipSource(source, category)) return RehomeOutcome.RETRY;
                if (previouslyPublished == null) {
                    boolean timesKept = true;
                    for (RehomeStaging item : staged) {
                        if (item.destination.exists()) {
                            logWarn("SD rehome publish collision: " + item.destination);
                            return RehomeOutcome.DROP;
                        }
                        if (item.source.length() != item.length
                                || item.source.lastModified() != item.modified)
                            return RehomeOutcome.RETRY;
                    }
                    for (RehomeStaging item : staged) {
                        // Internal is the only durable copy until the final rename: persist the
                        // retention clock first, so a crash can't leave an untracked original.
                        if (item.destination.equals(destination)) {
                            // A pending marker cannot hide the original or
                            // prove that a subsequently missing SD copy existed.
                            SurveillanceMarker queued = readSurveillanceMarker(source);
                            writeSurveillanceMarker(source, false,
                                    queued != null && sameSurveillanceSource(source, queued)
                                            ? queued.markedAt : System.currentTimeMillis());
                        }
                        java.nio.file.Files.move(item.temporary.toPath(), item.destination.toPath());
                        installed.add(item.destination);
                        // On the FINAL path, not the staging name: the orphan
                        // sweep must never consider an active copy 10 min old.
                        try {
                            java.nio.file.Files.setLastModifiedTime(item.destination.toPath(),
                                    java.nio.file.attribute.FileTime.fromMillis(item.modified));
                        } catch (java.io.IOException e) {
                            timesKept = false;
                        }
                    }
                    // A card that cannot keep times never will: one copy per clip, not per tick.
                    if (!timesKept || !matchesPublishedSurveillanceCopy(source, destination)) {
                        logWarn("SD rehome could not preserve MP4 timestamp; keeping internal: " + destination);
                        return RehomeOutcome.DROP;
                    }
                    // A successful read-back is the publication commit point.
                    // The marker is durable before the internal row is hidden.
                    writeSurveillanceMarker(source, true, System.currentTimeMillis());
                    publishedSurveillanceFallbacks.put(sourcePath, destination.getAbsolutePath());
                } else if (!hasPublishedSurveillanceMarker(source)) {
                    writeSurveillanceMarker(source, true, System.currentTimeMillis());
                }
                com.overdrive.app.server.RecordingsIndex idx =
                        com.overdrive.app.server.RecordingsIndex.getInstance();
                if (!idx.upsert(destination)) return RehomeOutcome.RETRY;
                idx.copyWatched(source, destination);
                // The destination has a durable, indexed copy; remove only the
                // old INDEX row, not the files that Telegram/photos still use.
                idx.removeByPath(sourcePath);
                File markerFile = surveillanceRetentionMarker(source);
                long markedAt = markerFile.isFile()
                        ? markerFile.lastModified() : System.currentTimeMillis();
                retainedSurveillanceSources.put(sourcePath, new RetainedSurveillanceSource(
                        category, destination, companions, markedAt + SURV_REHOME_RETAIN_MS));
                markStorageDirty(source);
                markStorageDirty(destination);
                logInfo("SD rehome indexed; retaining internal for 30 min (" + category + "): "
                        + sourcePath);
                return RehomeOutcome.COMPLETE;
            }
        } catch (Throwable t) {
            logWarn("SD rehome failed for " + source.getName()
                    + " (internal retained): " + t.getMessage());
            return RehomeOutcome.RETRY;
        } finally {
            for (RehomeStaging item : staged) {
                if (item.temporary.exists()) item.temporary.delete();
            }
            if (!publishedSurveillanceFallbacks.containsKey(sourcePath)) {
                if (hasPublishedSurveillanceMarker(source)
                        && matchesPublishedSurveillanceCopy(source, destination)) {
                    // A post-rename error cannot undo a durable publication.
                    publishedSurveillanceFallbacks.put(sourcePath, destination.getAbsolutePath());
                } else {
                    // The marker stays: a copy that failed or was stopped is tried again, also after a restart.
                    for (File file : installed) file.delete();
                }
            }
        }
    }

    static List<File> clipSidecars(File mp4, String category) {
        List<File> sidecars = new ArrayList<>();
        if (mp4 == null || mp4.getParentFile() == null || !mp4.getName().endsWith(".mp4")) {
            return sidecars;
        }
        if ("surveillance".equals(category)) return surveillanceEventSidecars(mp4);
        // Proximity clips share the recording geo/SRT sidecars and may
        // carry the sibling hero JPEG used by their notification preview.
        String stem = mp4.getName().substring(0, mp4.getName().length() - 4);
        for (String ext : sidecarExtensionsForCategory(category)) {
            File sidecar = new File(mp4.getParentFile(), stem + ext);
            if (RemovableStorageFs.isFile(sidecar)) sidecars.add(sidecar);
        }
        return sidecars;
    }

    /** Other clip types wait for all active writers; Sentry keeps its faster main-path retry. */
    private boolean isAnyClipEncoderWriting() {
        if (isEncoderWriting() || recordingActive.get()) return true;
        try {
            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                    com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
            if (pipeline != null && pipeline.getRecorder() != null) {
                com.overdrive.app.surveillance.HardwareEventRecorderGpu encoder =
                        pipeline.getRecorder().getEncoder();
                if (encoder != null && encoder.isPreRecordFlushInProgress()) return true;
            }
            com.overdrive.app.camera.OemDashcamPipeline oem =
                    com.overdrive.app.daemon.CameraDaemon.getOemDashcamPipeline();
            return oem != null && oem.isRecording();
        } catch (Throwable t) {
            logWarn("SD clip rehome: writer state unavailable; deferring: " + t.getMessage());
            return true;
        }
    }

    /** Files attached to one finalized event segment. The "_a" boundary is
     * important: event_..._2 is a distinct segment from event_... . */
    static List<File> surveillanceEventSidecars(File mp4) {
        List<File> siblings = new ArrayList<>();
        if (mp4 == null || mp4.getParentFile() == null
                || !mp4.getName().endsWith(".mp4")) return siblings;
        String stem = mp4.getName().substring(0, mp4.getName().length() - 4);
        for (String ext : sidecarExtensionsForCategory("surveillance")) {
            File sidecar = new File(mp4.getParentFile(), stem + ext);
            if (sidecar.isFile()) siblings.add(sidecar);
        }
        File[] thumbs = mp4.getParentFile().listFiles((dir, name) ->
                name.startsWith("thumb_" + stem + "_a") && name.endsWith(".jpg"));
        if (thumbs != null) Collections.addAll(siblings, thumbs);
        return siblings;
    }

    /** Stage a fully synced byte-for-byte copy without publishing it. Each
     * MiB costs at least ~150 ms; preserve source mtime for oldest-first reaps.
     * The .surv-rehome-* temporary name is explicitly swept on orphan cleanup. */
    static File stageSurveillanceMigrationFile(File src, File destinationDir) throws java.io.IOException {
        return stageSurveillanceMigrationFile(src, destinationDir, () -> true);
    }

    static File stageSurveillanceMigrationFile(File src, File destinationDir,
                                               java.util.function.BooleanSupplier continueCopy)
            throws java.io.IOException {
        long size = src.length(), modified = src.lastModified();
        java.nio.file.Path temp = java.nio.file.Files.createTempFile(
                destinationDir.toPath(), ".surv-rehome-", ".tmp");
        try {
            try (java.io.InputStream in = new java.io.BufferedInputStream(new java.io.FileInputStream(src));
                 java.io.FileOutputStream out = new java.io.FileOutputStream(temp.toFile())) {
                byte[] chunk = new byte[1024 * 1024];
                int n;
                while ((n = in.read(chunk)) != -1) {
                    if (!continueCopy.getAsBoolean()) {
                        throw new java.io.InterruptedIOException(
                                "SD rehome copy stopped because recording started");
                    }
                    out.write(chunk, 0, n);
                    try {
                        Thread.sleep(Math.max(1L, (n * 150L + 1024 * 1024 - 1) / (1024 * 1024)));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new java.io.InterruptedIOException("SD rehome copy interrupted");
                    }
                }
                out.getChannel().force(true);
            }
            if (temp.toFile().length() != size || src.length() != size
                    || src.lastModified() != modified)
                throw new java.io.IOException("source changed during SD copy: " + src);
            return temp.toFile();
        } catch (java.io.IOException | RuntimeException | Error t) {
            java.nio.file.Files.deleteIfExists(temp);
            throw t;
        }
    }

    /**
     * {@link #getLiveSurveillanceDir()}, but internal when its SD/USB fails the cheap liveness
     * probe right now: the availability flag lags a card that just dropped by up to two watchdog ticks.
     */
    public File getLiveSurveillanceDirIfMounted() {
        File live = getLiveSurveillanceDirUnlocked();
        StorageType volume = externalVolumeOf(live);
        if (volume == null) return live;
        String root = (volume == StorageType.SD_CARD) ? sdCardPath : usbPath;
        if (root != null && isPathLikelyMounted(root)) return live;
        File internal = internalSurveillanceDir;
        logWarn("Surveillance restart: " + volume + " at " + root + " is not reachable — using "
            + (internal != null ? internal.getAbsolutePath() : "the live dir"));
        return (internal != null) ? internal : live;
    }

    public File getProximityDir() {
        return proximityDir;
    }

    /**
     * Live proximity dir — the proximity analogue of {@link #getLiveSurveillanceDir()}.
     * Resolves the configured RECORDINGS (ACC-ON) volume DIRECTLY rather than reading
     * the frozen {@code proximityDir} field, which {@link #updateActiveDirectories()}
     * stops updating once a surveillance arm session latches active (the proximity
     * branch there is gated on {@code !surveillanceActive.get()}). Without this, a
     * proximity recording that starts during an armed session — or right after a
     * boot/intermittent SD mount lands — would read the stale internal fallback even
     * though the configured SD is now mounted. Mirrors the recordings-volume resolve
     * (no ENOSPC redirect: proximity has no per-segment fallback of its own) and falls
     * back to internal when the external is genuinely unavailable. Held under
     * {@code proximityCleanupLock} for a consistent {availability, dir} read.
     */
    public File getLiveProximityDir() {
        synchronized (proximityCleanupLock) {
            ResolvedDir r = resolveActive(recordingsStorageType,
                internalProximityDir, sdCardProximityDir, usbProximityDir, "proximity");
            return r.dir;
        }
    }

    static boolean isSettledTripTelemetryFile(String name, long modifiedAt, long now) {
        return name != null && name.endsWith(".jsonl.gz")
                && modifiedAt > 0L && now - modifiedAt >= TRIP_REHOME_SETTLE_MS;
    }

    static void sortTripTelemetryOldestFirst(File[] files) {
        if (files != null) {
            java.util.Arrays.sort(files, (left, right) -> Long.compare(
                    RemovableStorageFs.lastModified(left), RemovableStorageFs.lastModified(right)));
        }
    }

    static void preserveTripTelemetryMtime(File destination, long modifiedAt) {
        if (destination == null || modifiedAt <= 0L) return;
        try {
            java.nio.file.Files.setLastModifiedTime(destination.toPath(),
                    java.nio.file.attribute.FileTime.fromMillis(modifiedAt));
        } catch (Exception e) {
            logWarn("SD trip rehome could not preserve mtime for " + destination + ": "
                    + e.getMessage());
        }
    }

    /**
     * Move settled finalized trip telemetry from the internal fallback to the
     * configured SD trips directory. The database path is repointed only after
     * a complete destination copy has been verified; the internal source is
     * removed only after that DB update succeeds.
     */
    private void rehomeOlderInternalTrips(long now) {
        long tick = android.os.SystemClock.elapsedRealtime();
        if (tick - lastOlderTripScanMs < 60_000L) return;
        lastOlderTripScanMs = tick;
        if (tripsStorageType != StorageType.SD_CARD || !sdCardAvailable || sdCardPath == null
                || internalTripsDir == null || sdCardTripsDir == null
                || isWriteFaulted(StorageType.SD_CARD) || activeTripFilePath != null
                || isAnyClipEncoderWriting()) return;

        File[] files = listTripFilesBounded(internalTripsDir);
        if (files == null || files.length == 0
                || !Boolean.TRUE.equals(isMountWritableBounded(StorageType.SD_CARD))) return;
        com.overdrive.app.trips.TripAnalyticsManager manager =
                com.overdrive.app.daemon.CameraDaemon.getTripAnalyticsManager();
        com.overdrive.app.trips.TripDatabase database = manager != null ? manager.getDatabase() : null;
        if (database == null || database.isRecoveryInProgress()) return;

        sortTripTelemetryOldestFirst(files);
        int attempts = 0;
        int moved = 0;
        for (File source : files) {
            if (attempts >= OLDER_TRIP_ATTEMPTS_PER_TICK) break;
            if (!RemovableStorageFs.isFile(source)
                    || !isSettledTripTelemetryFile(source.getName(),
                            RemovableStorageFs.lastModified(source), now)
                    || RemovableStorageFs.length(source) <= 0L
                    || isSafeKeepProtectedTripSource(source)) continue;
            Long retryAt = olderTripsRetryAfterMs.get(source.getAbsolutePath());
            if (retryAt != null && now < retryAt) continue;
            olderTripsRetryAfterMs.remove(source.getAbsolutePath());

            attempts++;
            File destination = new File(sdCardTripsDir, source.getName());
            if (!database.canRepointTelemetryFilePath(
                    source.getAbsolutePath(), destination.getAbsolutePath())) {
                olderTripsRetryAfterMs.put(source.getAbsolutePath(), now + 10L * 60_000L);
                continue;
            }
            long sourceLength = RemovableStorageFs.length(source);
            long sourceModified = RemovableStorageFs.lastModified(source);
            boolean publishedHere = false;
            boolean databaseUpdated = false;
            File temporary = null;
            try {
                if (destination.exists()) {
                    if (!sameTripTelemetryBytes(source, destination)) {
                        logWarn("SD trip rehome name collision; keeping internal: " + destination);
                        continue;
                    }
                } else {
                    long reserveBytes = physicalFreeEmergencyFloorBytes(getSdCardTotalSpace())
                            + TRIP_REHOME_EXTRA_RESERVE_BYTES;
                    if (getSdCardFreeSpace() < sourceLength + reserveBytes) continue;
                    if (!RemovableStorageFs.isDirectory(sdCardTripsDir)
                            && !RemovableStorageFs.mkdirs(sdCardTripsDir)) continue;
                    // Potentially slow SD I/O is deliberately outside tripsCleanupLock.
                    temporary = stageTripTelemetryFile(source, sdCardTripsDir);
                    if (!destination.exists()) {
                        java.nio.file.Files.move(temporary.toPath(), destination.toPath());
                        temporary = null;
                        publishedHere = true;
                    }
                    if (!sameTripTelemetryBytes(source, destination)) {
                        logWarn("SD trip rehome verification failed; keeping " + source);
                        continue;
                    }
                }
                if (RemovableStorageFs.length(source) != sourceLength
                        || RemovableStorageFs.lastModified(source) != sourceModified
                        || !sameTripTelemetryBytes(source, destination)) {
                    logWarn("SD trip rehome source changed before DB update; keeping " + source);
                    continue;
                }
                preserveTripTelemetryMtime(destination, sourceModified);

                synchronized (tripsCleanupLock) {
                    if (tripsStorageType != StorageType.SD_CARD || !sdCardAvailable
                            || isWriteFaulted(StorageType.SD_CARD) || activeTripFilePath != null
                            || isProtectedTripFile(source) || isSafeKeepProtectedTripSource(source)
                            || !RemovableStorageFs.isFile(source)
                            || RemovableStorageFs.length(source) != sourceLength
                            || !database.repointTelemetryFilePath(
                                    source.getAbsolutePath(), destination.getAbsolutePath())) continue;
                    databaseUpdated = true;
                    if (RemovableStorageFs.delete(source)) {
                        olderTripsRetryAfterMs.remove(source.getAbsolutePath());
                        moved++;
                        markStorageDirty();
                        logInfo("SD trip rehome moved " + source.getName());
                    } else {
                        logWarn("SD trip rehome published but could not remove internal source: " + source);
                    }
                }
            } catch (Throwable t) {
                logWarn("SD trip rehome failed for " + source.getName()
                        + "; internal source kept: " + t.getMessage());
            } finally {
                if (temporary != null && temporary.exists()) temporary.delete();
                // A failed attempt must not leave a duplicate that masks later retries.
                if (publishedHere && !databaseUpdated && RemovableStorageFs.isFile(source)) {
                    RemovableStorageFs.delete(destination);
                }
                if (!databaseUpdated && RemovableStorageFs.isFile(source)) {
                    olderTripsRetryAfterMs.put(source.getAbsolutePath(), now + 10L * 60_000L);
                }
            }
        }
        if (moved > 0) logInfo("SD trip rehome moved " + moved + " telemetry files");
    }

    private boolean isSafeKeepProtectedTripSource(File source) {
        try {
            return com.overdrive.app.safekeep.SafeKeep.isTripTelemetryWaitingToUpload(source)
                    || com.overdrive.app.safekeep.SafeKeep.retainedAmong(
                            java.util.Collections.singletonList(source), Long.MAX_VALUE)
                            .contains(source.getAbsolutePath());
        } catch (Throwable t) {
            logWarn("SD trip rehome: SafeKeep state unavailable; keeping " + source + ": "
                    + t.getMessage());
            return true;
        }
    }

    /** Trip staging uses the trips reaper's .jsonl.gz.tmp orphan-sweep suffix. */
    static File stageTripTelemetryFile(File source, File destinationDir) throws java.io.IOException {
        if (source == null || destinationDir == null || !source.isFile()
                || source.length() <= 0L) {
            throw new java.io.IOException("invalid trip telemetry source");
        }
        if (!RemovableStorageFs.isDirectory(destinationDir)
                && !RemovableStorageFs.mkdirs(destinationDir)) {
            throw new java.io.IOException("cannot create trips destination: " + destinationDir);
        }
        long length = source.length();
        long modified = source.lastModified();
        File temporary = java.nio.file.Files.createTempFile(
                destinationDir.toPath(), ".trip-rehome-", ".jsonl.gz.tmp").toFile();
        boolean complete = false;
        try {
            try (java.io.BufferedInputStream input =
                         new java.io.BufferedInputStream(new java.io.FileInputStream(source));
                 java.io.FileOutputStream output = new java.io.FileOutputStream(temporary)) {
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                output.getFD().sync();
            }
            if (!source.isFile() || source.length() != length
                    || source.lastModified() != modified || temporary.length() != length
                    || !sameTripTelemetryBytes(source, temporary)) {
                throw new java.io.IOException("trip telemetry changed or staged bytes differ: " + source);
            }
            complete = true;
            return temporary;
        } finally {
            if (!complete) temporary.delete();
        }
    }

    static boolean sameTripTelemetryBytes(File first, File second) {
        if (first == null || second == null || !first.isFile() || !second.isFile()
                || first.length() != second.length()) return false;
        try (java.io.BufferedInputStream left =
                     new java.io.BufferedInputStream(new java.io.FileInputStream(first));
             java.io.BufferedInputStream right =
                     new java.io.BufferedInputStream(new java.io.FileInputStream(second))) {
            byte[] a = new byte[32 * 1024];
            byte[] b = new byte[32 * 1024];
            while (true) {
                int readA = left.read(a);
                int readB = right.read(b);
                if (readA != readB) return false;
                if (readA < 0) return true;
                for (int i = 0; i < readA; i++) if (a[i] != b[i]) return false;
            }
        } catch (java.io.IOException e) {
            return false;
        }
    }

    public File getTripsDir() {
        return tripsDir;
    }
    
    public String getRecordingsPath() {
        return recordingsDir.getAbsolutePath();
    }
    
    public String getSurveillancePath() {
        return surveillanceDir.getAbsolutePath();
    }
    
    public String getTripsPath() {
        return tripsDir.getAbsolutePath();
    }
    
    /**
     * Fix permissions on all storage directories and files.
     * Call this from daemon startup to ensure UI app can read recordings.
     * Note: chmod doesn't work on FUSE - rely on MediaScanner broadcast for cross-UID visibility.
     */
    public void fixAllPermissions() {
        // Fix directory permissions synchronously (fast, no I/O contention)
        File baseDir = new File(INTERNAL_BASE_DIR);
        if (RemovableStorageFs.exists(baseDir)) {
            RemovableStorageFs.setReadable(baseDir, true, false);
            RemovableStorageFs.setExecutable(baseDir, true, false);
        }
        fixDirectoryPermissions(recordingsDir);
        fixDirectoryPermissions(surveillanceDir);
        fixDirectoryPermissions(proximityDir);
        fixDirectoryPermissions(tripsDir);
        
        // Make all existing files world-readable (chmod 666).
        // Required for: (1) UI app (different UID) to read files directly,
        // (2) FUSE layer on BYD Android to allow File.listFiles() to see them.
        // This is fast (no shell processes) — just Java File.setReadable() calls.
        makeFilesReadable(recordingsDir);
        makeFilesReadable(surveillanceDir);
        makeFilesReadable(proximityDir);
        makeFilesReadable(tripsDir);
        
        // Incremental MediaScanner catch-up on mediaScanExecutor: the newest files since the
        // watermark, capped, one bounded command at a time.
        enqueueMediaScan(() -> {
            long lastScanTimestamp = loadLastBroadcastTimestamp();
            long scanStartTime = System.currentTimeMillis();

            List<File> pending = selectStartupMediaScanBatch(
                    java.util.Arrays.asList(recordingsDir, surveillanceDir, proximityDir),
                    lastScanTimestamp,
                    scanStartTime,
                    MAX_STARTUP_MEDIA_SCAN_FILES,
                    STARTUP_MISSING_MARKER_WINDOW_MS);

            int count = broadcastStartupBatch(
                    pending,
                    this::broadcastFile,
                    this::saveLastBroadcastTimestampIfNewer,
                    BROADCAST_THROTTLE_MS,
                    MAX_CONSECUTIVE_SCAN_TIMEOUTS);

            if (count >= 0) {
                saveLastBroadcastTimestampIfNewer(scanStartTime);
                if (count > 0) {
                    logInfo("MediaScanner broadcast complete: " + count + " new files indexed");
                } else {
                    logDebug("MediaScanner: no new files to broadcast since last scan");
                }
            }
        });
    }
    
    /** Marker file that stores the epoch millis of the last successful broadcast scan. */
    private static final String BROADCAST_MARKER_FILE = com.overdrive.app.util.ScratchRoot.path("overdrive_last_mediascan");
    
    /** Throttle delay between serialized file scans (ms). */
    private static final long BROADCAST_THROTTLE_MS = 50;
    private static final long MEDIA_SCAN_EXEC_TIMEOUT_MS = 5_000L;
    private static final int MAX_STARTUP_MEDIA_SCAN_FILES = 50;
    private static final long STARTUP_MISSING_MARKER_WINDOW_MS = 24L * 60L * 60L * 1000L;
    private static final int MAX_CONSECUTIVE_SCAN_TIMEOUTS = 2;
    
    /**
     * Load the timestamp of the last successful MediaScanner broadcast.
     * Returns 0 if no marker exists (first run — bounded by the missing-marker window).
     */
    private long loadLastBroadcastTimestamp() {
        synchronized (broadcastMarkerLock) {
            return loadLastBroadcastTimestampLocked();
        }
    }

    private long loadLastBroadcastTimestampLocked() {
        long parsed = readTimestampMarker(new File(BROADCAST_MARKER_FILE));
        if (parsed == 0L) {
            logDebug("No broadcast marker found, will run bounded catch-up scan");
        }
        return parsed;
    }

    static long readTimestampMarker(File marker) {
        if (marker == null || !RemovableStorageFs.isFile(marker)) return 0L;
        try (java.util.Scanner scanner = new java.util.Scanner(marker)) {
            if (!scanner.useDelimiter("\\A").hasNext()) return 0L;
            String content = scanner.next().trim();
            return content.isEmpty() ? 0L : Math.max(0L, Long.parseLong(content));
        } catch (Exception e) {
            return 0L;
        }
    }

    static boolean writeTimestampMarkerIfNewer(File marker, long candidateTimestamp) {
        if (marker == null || candidateTimestamp <= 0L) return false;
        if (candidateTimestamp <= readTimestampMarker(marker)) return false;
        try (java.io.Writer fw = new java.io.OutputStreamWriter(
                RemovableStorageFs.openOutput(marker), java.nio.charset.StandardCharsets.UTF_8)) {
            fw.write(String.valueOf(candidateTimestamp));
            return true;
        } catch (Exception e) {
            logWarn("Failed to save broadcast marker: " + e.getMessage());
            return false;
        }
    }
    
    /** Advances the watermark monotonically so files already indexed are not re-broadcast at the next start. */
    private void saveLastBroadcastTimestampIfNewer(long timestamp) {
        if (timestamp <= 0L) return;
        synchronized (broadcastMarkerLock) {
            if (lastBroadcastTimestampCache == 0L) {
                lastBroadcastTimestampCache = loadLastBroadcastTimestampLocked();
            }
            if (timestamp <= lastBroadcastTimestampCache) return;
            if (writeTimestampMarkerIfNewer(new File(BROADCAST_MARKER_FILE), timestamp)) {
                lastBroadcastTimestampCache = timestamp;
            }
        }
    }
    
    /**
     * Up to {@code maxFiles} of the newest {@code .mp4} files in {@code dirs} modified after the
     * watermark (or within {@code missingMarkerWindowMs} when there is none), oldest first.
     */
    static List<File> selectStartupMediaScanBatch(
            List<File> dirs,
            long lastScanTimestamp,
            long scanStartTimeMs,
            int maxFiles,
            long missingMarkerWindowMs) {
        List<File> eligible = new ArrayList<>();
        if (dirs == null || maxFiles <= 0) return eligible;

        long cutoff = (lastScanTimestamp > 0L)
                ? lastScanTimestamp
                : Math.max(0L, scanStartTimeMs - Math.max(0L, missingMarkerWindowMs));

        final java.util.Map<File, Long> mtimes = new java.util.HashMap<>();
        for (File dir : dirs) {
            if (dir == null || !RemovableStorageFs.exists(dir)) continue;
            File[] files = RemovableStorageFs.listFiles(dir, (d, name) -> name.endsWith(".mp4"));
            if (files == null || files.length == 0) continue;
            for (File f : files) {
                if (f == null) continue;
                long mtime = RemovableStorageFs.lastModified(f);
                if (mtime > cutoff && RemovableStorageFs.isFile(f)) {
                    eligible.add(f);
                    mtimes.put(f, mtime);
                }
            }
        }
        if (eligible.isEmpty()) return eligible;

        // One stat per file above; oldest-to-newest so checkpoints only move forward.
        eligible.sort((a, b) -> Long.compare(mtimes.get(b), mtimes.get(a)));
        List<File> batch = eligible.size() > maxFiles
                ? new ArrayList<>(eligible.subList(0, maxFiles))
                : eligible;
        Collections.reverse(batch);
        return batch;
    }

    /**
     * Scans {@code batch} in order, checkpointing the watermark every 5 indexed files.
     * @return files indexed, or -1 after {@code maxConsecutiveTimeouts} failures in a row
     */
    static int broadcastStartupBatch(
            List<File> batch,
            MediaScanAction scanAction,
            WatermarkCheckpoint checkpoint,
            long throttleMs,
            int maxConsecutiveTimeouts) {
        if (batch == null || batch.isEmpty() || scanAction == null) return 0;

        int indexed = 0;
        int consecutiveTimeouts = 0;
        for (int i = 0; i < batch.size(); i++) {
            File f = batch.get(i);
            if (i > 0 && throttleMs > 0L) {
                try {
                    Thread.sleep(throttleMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
            }

            boolean ok = false;
            try {
                ok = scanAction.scan(f);
            } catch (Exception e) {
                logWarn("Startup scan failed for " + f.getName() + ": " + e.getMessage());
            }

            if (ok) {
                consecutiveTimeouts = 0;
                indexed++;
                if (checkpoint != null && indexed % 5 == 0) {
                    long mtime = RemovableStorageFs.lastModified(f);
                    if (mtime > 0L) checkpoint.accept(mtime);
                }
            } else {
                consecutiveTimeouts++;
                if (maxConsecutiveTimeouts > 0 && consecutiveTimeouts >= maxConsecutiveTimeouts) {
                    logWarn("MediaScanner startup catch-up aborted after "
                            + consecutiveTimeouts + " consecutive timeouts ("
                            + indexed + "/" + batch.size() + " indexed)");
                    return -1;
                }
            }
        }
        return indexed;
    }
    
    // ==================== Limit Getters/Setters ====================
    
    public long getRecordingsLimitMb() {
        return recordingsLimitMb;
    }

    public long getSurveillanceLimitMb() {
        return surveillanceLimitMb;
    }

    public long getTripsLimitMb() {
        return tripsLimitMb;
    }

    /**
     * The retention limit (MB) ACTUALLY being enforced for a category right now —
     * the configured limit clamped to what the currently-active volume can hold.
     * Equals the configured limit in normal operation; during a fallback to internal
     * it's {@code min(configured, internal capacity)}. The UI shows this (alongside
     * the configured value) so a user whose external volume is full/absent sees the
     * honest "saving to internal: enforcing N MB" number rather than a limit the
     * fallback volume can never reach. Categories: recordings/surveillance/proximity/trips.
     */
    public long getEffectiveLimitMb(String category) {
        return effectiveReapLimitMb(activeTypeForCategory(category), configuredLimitMbForCategory(category));
    }
    
    // Runtime limit setters clamp with loadTimeCeilingMb (NOT the strict
    // getEffectiveMaxLimitMb) so a save while the configured external volume is
    // merely UNMOUNTED does not silently shrink the persisted limit to internal's
    // ceiling with no upward re-clamp on remount. When the volume IS mounted,
    // loadTimeCeilingMb returns the real ceiling so a genuine smaller-volume swap
    // is still clamped. Runtime over-fill during a fallback stays bounded by
    // effectiveReapLimitBytes. Mirrors loadConfig's load-time clamp (see ~line 2116).
    // Take configChangeLock around the read-modify-write so a concurrent
    // reclampLimitsToMountedCeilings() (now fired on several remount-success paths)
    // or a peer setter can't interleave and lose this update on the static long
    // *LimitMb fields. Same monitor the storage-type setters and reclamp use.
    public void setRecordingsLimitMb(long limitMb) {
        synchronized (configChangeLock) {
            recordingsLimitMb = limitMb == 0 ? 0 : Math.max(MIN_LIMIT_MB, Math.min(loadTimeCeilingMb(recordingsStorageType), limitMb));
            saveConfig();
        }
        markStorageDirty();  // idle gate: a lowered cap may need a reap
    }

    public void setSurveillanceLimitMb(long limitMb) {
        synchronized (configChangeLock) {
            surveillanceLimitMb = limitMb == 0 ? 0 : Math.max(MIN_LIMIT_MB, Math.min(loadTimeCeilingMb(surveillanceStorageType), limitMb));
            saveConfig();
        }
        markStorageDirty();  // idle gate: a lowered cap may need a reap
    }

    public void setTripsLimitMb(long limitMb) {
        synchronized (configChangeLock) {
            tripsLimitMb = limitMb == 0 ? 0 : Math.max(MIN_LIMIT_MB, Math.min(loadTimeCeilingMb(tripsStorageType), limitMb));
            saveConfig();
        }
        markStorageDirty();  // idle gate: a lowered cap may need a reap
    }
    
    // ==================== Storage Type Getters/Setters ====================

    /** The user's persisted choice. May not match where files are actually
     *  written if the external volume isn't currently available — see
     *  {@link #getActiveRecordingsStorageType}. */
    public StorageType getRecordingsStorageType() {
        return recordingsStorageType;
    }

    public StorageType getSurveillanceStorageType() {
        return surveillanceStorageType;
    }

    public StorageType getTripsStorageType() {
        return tripsStorageType;
    }

    /**
     * The storage type that recordings are actually being written to right
     * now. Returns INTERNAL if the configured external volume isn't
     * currently mounted. UI should show this (with the configured value as
     * a secondary "you wanted X, currently using Y" hint when they differ).
     */
    public StorageType getActiveRecordingsStorageType() {
        // A mounted-but-FULL external volume keeps its availability flag true
        // (ENOSPC surfaces on write, not on canWrite of a 0-free dir), so the
        // mount-based normalizeStorageType alone would still report the
        // external type while the ENOSPC fallback quietly writes to internal.
        // Reflect that redirect so the UI's "saving to internal" banner fires
        // for the disk-full case too, not only the unmounted case.
        if (recordingsEnospcFallbackActive
                && recordingsStorageType != StorageType.INTERNAL) {
            return StorageType.INTERNAL;
        }
        // Same for a card latched as refusing writes (isWriteFaulted is never true for INTERNAL).
        if (isWriteFaulted(recordingsStorageType)) return StorageType.INTERNAL;
        return normalizeStorageType(recordingsStorageType);
    }

    public StorageType getActiveSurveillanceStorageType() {
        // Clips redirected off a card that refuses writes: INTERNAL, so the reaper scopes
        // to internal + its clamped limit instead of reaping it against the SD limit.
        if (isWriteFaulted(surveillanceStorageType)) return StorageType.INTERNAL;
        return normalizeStorageType(surveillanceStorageType);
    }

    /** The surveillance type for status display: a full-card redirect reads as INTERNAL. Never used for cleanup scope. */
    public StorageType getReportedSurveillanceStorageType() {
        if (surveillanceEnospcRedirected && surveillanceStorageType != StorageType.INTERNAL) {
            return StorageType.INTERNAL;
        }
        return getActiveSurveillanceStorageType();
    }

    public StorageType getActiveTripsStorageType() {
        if (isWriteFaulted(tripsStorageType)) return StorageType.INTERNAL;
        return normalizeStorageType(tripsStorageType);
    }

    /**
     * Set recordings storage type (INTERNAL or SD_CARD).
     * @param type The storage type to use
     * @return true if successfully changed, false if SD card not available
     */
    public boolean setRecordingsStorageType(StorageType type) {
        // FIX (audit R8, LOW): serialize concurrent setters so a fast
        // double-fire from the web UI / HTTP pool can't interleave
        // recordingsStorageType writes, pendingOutputDirOverride pushes,
        // and saveConfig persistence. configChangeLock is shared with the
        // peer setSurveillance/setTrips methods so cross-category races
        // are also serialized (saveConfig is a single shared file write).
        //
        // LOCK ORDER (mountLock → configChangeLock): this method holds
        // configChangeLock AND calls the mount path (ensureExternalAvailable →
        // ensureVolumeMounted, which takes mountLock). Meanwhile the mount path's
        // reclampLimitsToMountedCeilings() takes configChangeLock while holding
        // mountLock. Acquiring mountLock FIRST here makes the global order one-way
        // (mountLock → configChangeLock) so those two can't deadlock. Both locks
        // are reentrant, so the nested ensureVolumeMounted re-acquires mountLock
        // harmlessly.
        mountLock.lock();  // lock order mountLock -> configChangeLock
        try {
        synchronized (configChangeLock) {
        if (!ensureExternalAvailable(type, "recordings")) return false;

        final StorageType previousRecordingsType = recordingsStorageType;
        recordingsStorageType = type;
        // Clear any stale ENOSPC full-fallback signal: the user just (re)chose
        // a target, so the next segment re-evaluates free space fresh. Without
        // this, switching away from a full volume could leave the banner stuck.
        recordingsEnospcFallbackActive = false;
        // Re-clamp the persisted limit against the new volume's effective max
        // (e.g., user switches from SD to USB, USB is smaller). Limit may
        // need to shrink before updateActiveDirectories runs cleanup.
        //
        // FIX (audit, MEDIUM): only DOWN-clamp when the live StatFs read is
        // genuinely positive. The web POST echoes the storage TYPE on every
        // limit save, so this runs constantly — and getEffectiveMaxLimitMb()
        // collapses to internal's ~8GB ceiling whenever the live volume read
        // returns 0/throws (FUSE/vold hiccup) even though sdCardAvailable still
        // reports the card mounted. Clamping on that transient zero would
        // permanently shrink a valid persisted external limit (reclamp only
        // GROWS back, never restores the original intent). A genuine smaller
        // SWAP still reads live>0 and clamps correctly; runtime over-fill on a
        // transient zero is already bounded by effectiveReapLimitBytes.
        long liveTotal = liveVolumeTotalBytes(type);
        if (liveTotal > 0) {
            // Reuse the single read that just cleared the transient-zero guard —
            // do NOT call getEffectiveMaxLimitMb(type), which performs its OWN
            // fresh StatFs read that can race to 0 (read#1 positive, read#2 zero
            // on a flaky FUSE mount) and collapse to internal's ~8GB ceiling,
            // irreversibly shrinking the persisted external limit + mass-reaping
            // the card. volumeCeilingMb(liveTotal) is exactly the transform
            // getEffectiveMaxLimitMb applies for a positive total (mirrors the
            // converged reclampCeilingMb path).
            long ceilingMb = volumeCeilingMb(liveTotal);
            recordingsLimitMb = recordingsLimitMb == 0 ? 0 : Math.max(MIN_LIMIT_MB, Math.min(ceilingMb, recordingsLimitMb));
            // Proximity follows THIS volume (see configuredTypeForCategory), so it
            // clamps here — the surveillance setter used to do it against the wrong
            // volume's ceiling while this one skipped it entirely.
            proximityLimitMb  = Math.max(MIN_LIMIT_MB, Math.min(ceilingMb, proximityLimitMb));
        }
        updateActiveDirectories();
        saveConfig();
        logInfo("Recordings storage type set to: " + type);

        // Re-arm the volume watchdog so a transition INTERNAL → SD/USB during
        // ACC=ON brings up the per-minute remount loop, and SD/USB → INTERNAL
        // tears it down when no longer needed. startSdCardWatchdog is
        // idempotent and self-gating (returns early when no category is on
        // an external volume), so we can call it unconditionally here.
        try {
            startSdCardWatchdog();
            logInfo("setRecordingsStorageType: volume watchdog re-armed for type=" + type);
        } catch (Throwable t) {
            logWarn("setRecordingsStorageType: could not re-arm volume watchdog: " + t.getMessage());
        }

        // Push the new recordings dir into the live pano recorder so an
        // in-progress CONTINUOUS / DRIVE_MODE session lands future segments
        // on the freshly selected volume. Without this, the recorder keeps
        // writing to the dir captured at startRecording time until the next
        // mode toggle or hot remount cycle (watchdog at line ~4229 only
        // covers unmount/remount, not user-initiated type swaps).
        //
        // Bypass getRecordingsDir() / the volatile field: when a recording is
        // active, updateActiveDirectories SKIPS the recordingsDir swap (per
        // the active-recording guard at line ~1658), so the field still
        // points at the OLD volume. Resolve the new dir directly from the
        // freshly-set type so the user's choice actually reaches the
        // recorder override even mid-session.
        try {
            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
            if (pipeline != null && pipeline.getRecorder() != null) {
                ResolvedDir r = resolveActive(type,
                    internalRecordingsDir, sdCardRecordingsDir, usbRecordingsDir, "recordings");
                java.io.File newRecordingsDir = r.dir;
                pipeline.getRecorder().setOutputDir(newRecordingsDir);
                logInfo("setRecordingsStorageType: pano recorder output dir updated to "
                    + (newRecordingsDir != null ? newRecordingsDir.getAbsolutePath() : "null")
                    + " (resolved=" + r.resolved
                    + "; in-flight segment keeps prior path; future segments use new dir)");
                // FIX (audit R4): if a CONTINUOUS / DRIVE_MODE session is
                // mid-flight, the encoder's segmentBasePath was latched at
                // startRecording time and segment rotations stay on the OLD
                // volume until the next mode toggle. Force a stopRecording on
                // the wrapper so the listener bridge clears recordingActive,
                // then RMM's wedge ticker (or the next activateMode call)
                // performs a fresh startRecording that picks up the new
                // pendingOutputDirOverride. We lose ≈ one segment-second but
                // the user's storage-type choice takes effect within seconds
                // instead of waiting for the next ACC cycle.
                try {
                    if (pipeline.getRecorder().isRecording()) {
                        logWarn("setRecordingsStorageType: recording active, "
                            + "forcing pipeline.stopRecording so override applies on next start");
                        // FIX (audit R7, HIGH): use pipeline.stopRecording() not
                        // recorder.stopRecording(). The wrapper-only stop leaves
                        // pipeline.currentMode=NORMAL_RECORDING + recordingMode=true,
                        // which makes RMM.runActivateGuarded short-circuit on
                        // pipeline.isNormalRecordingMode() and never re-issue
                        // pipeline.startRecording() — pendingOutputDirOverride
                        // is never consumed, recording is silently lost until
                        // next ACC cycle. pipeline.stopRecording() additionally
                        // clears recordingMode, currentMode=IDLE, and
                        // pendingRecordingDir/Prefix so the next activateMode
                        // is allowed and consumes the new override.
                        pipeline.stopRecording();
                        // FIX (audit R5, MEDIUM): kick RMM to re-evaluate mode
                        // immediately so the next startRecording fires within
                        // a tick instead of waiting for the wedge ticker / next
                        // ACC cycle. resyncFromHardware reads currentMode +
                        // accIsOn fresh and re-issues activateMode → which
                        // consumes the just-pushed setOutputDir override.
                        // Caller is HTTP / settings-save thread; resyncFromHardware
                        // dispatches to its own executor and returns quickly.
                        try {
                            com.overdrive.app.recording.RecordingModeManager rmm =
                                com.overdrive.app.daemon.CameraDaemon.getRecordingModeManager();
                            if (rmm != null) {
                                rmm.resyncFromHardware("storage-type-switch-recordings");
                                logInfo("setRecordingsStorageType: kicked RMM "
                                    + "resyncFromHardware to re-arm recording on new volume");
                            }
                        } catch (Throwable rt) {
                            logWarn("setRecordingsStorageType: RMM resync kick threw: "
                                + rt.getMessage());
                        }
                    }
                } catch (Throwable t) {
                    logWarn("setRecordingsStorageType: stopRecording for re-segment threw: "
                        + t.getMessage());
                }
            } else {
                logInfo("setRecordingsStorageType: no live pano recorder, recorder dir push skipped");
            }
        } catch (Throwable t) {
            logWarn("setRecordingsStorageType: could not push recorder dir: " + t.getMessage());
        }

        // Only a switch to SD offers cleanup; re-saving the same type must not undo "off".
        if (type == StorageType.SD_CARD && previousRecordingsType != StorageType.SD_CARD) {
            autoEnableCdrCleanup();
        }

        // FIX (audit R8, MEDIUM): re-arm RecordingsIndex against the new
        // volume's recordings dir + reconcile so events.html / native
        // fragment lists stop showing the OLD volume's clips. Without
        // this, FileObservers continue watching the old dir set and new
        // cam_*.mp4 segments on the new volume don't fire events — UI
        // shows stale data until the 1-hour periodic reconcile. Mirrors
        // the existing notifyRecordingsIndexOfStorageChange calls in the
        // SD/USB watchdog success branches (lines 4454, 4677).
        try {
            notifyRecordingsIndexOfStorageChange("set-recordings-storage-type");
            logInfo("setRecordingsStorageType: re-armed RecordingsIndex for type=" + type);
        } catch (Throwable t) {
            logWarn("setRecordingsStorageType: RecordingsIndex re-arm failed: " + t.getMessage());
        }
        // Idle gate: a configured-type change alters measurement/limit scope
        // even when the ACTIVE dir doesn't move (e.g. selecting an absent SD
        // flips fallback semantics with writes still on internal), which the
        // dir-compare bump in updateActiveDirectories can't see.
        markStorageDirty();
        return true;
        } // end synchronized(configChangeLock) — FIX audit R8 LOW
        } finally { mountLock.unlock(); } // lock order mountLock -> configChangeLock
    }

    /**
     * Set surveillance storage type (INTERNAL or SD_CARD).
     * @param type The storage type to use
     * @return true if successfully changed, false if SD card not available
     */
    public boolean setSurveillanceStorageType(StorageType type) {
        // FIX (audit R8, LOW): peer setter — share configChangeLock with
        // setRecordingsStorageType / setTripsStorageType.
        // LOCK ORDER (mountLock → configChangeLock): see setRecordingsStorageType.
        mountLock.lock();  // lock order mountLock -> configChangeLock
        try {
        synchronized (configChangeLock) {
        if (!ensureExternalAvailable(type, "surveillance")) return false;

        final StorageType previousSurveillanceType = surveillanceStorageType;
        surveillanceStorageType = type;
        // FIX (audit, MEDIUM): only DOWN-clamp on a genuinely positive live
        // StatFs read — see setRecordingsStorageType for the full rationale (a
        // transient 0/exception read must not permanently shrink the persisted
        // external limit).
        long liveTotal = liveVolumeTotalBytes(type);
        if (liveTotal > 0) {
            // Reuse the single guard-clearing read; getEffectiveMaxLimitMb(type)
            // would do a second StatFs read that can race to 0 and collapse to
            // internal's ~8GB ceiling (see setRecordingsStorageType).
            long ceilingMb = volumeCeilingMb(liveTotal);
            surveillanceLimitMb = surveillanceLimitMb == 0 ? 0 : Math.max(MIN_LIMIT_MB, Math.min(ceilingMb, surveillanceLimitMb));
            // NOT proximity: it rides RECORDINGS' volume (configuredTypeForCategory /
            // activeTypeForCategory both map proximity → recordingsStorageType), so
            // clamping it here shrank it to the ceiling of a volume it never writes to.
            // Pointing surveillance at a small USB stick permanently cut proximity's
            // limit on internal — and reclamp only ever grows back toward a ceiling,
            // never restores the user's original number. Its own clamp lives in
            // setRecordingsStorageType alongside recordingsLimitMb.
        }
        updateActiveDirectories();
        saveConfig();
        logInfo("Surveillance storage type set to: " + type);

        // Re-arm the volume watchdog: a transition INTERNAL → SD/USB during
        // ACC=ON must bring up the remount loop so a transient unmount during
        // the drive (kernel hiccup, FUSE bridge reset) is recovered before
        // the next ACC cycle. Idempotent + self-gating.
        try {
            startSdCardWatchdog();
            logInfo("setSurveillanceStorageType: volume watchdog re-armed for type=" + type);
        } catch (Throwable t) {
            logWarn("setSurveillanceStorageType: could not re-arm volume watchdog: " + t.getMessage());
        }

        if (type == StorageType.SD_CARD && previousSurveillanceType != StorageType.SD_CARD) {
            autoEnableCdrCleanup();
        }

        // FIX (audit R8, MEDIUM): symmetric with setRecordingsStorageType.
        // Recordings live alongside surveillance events on the same volume
        // family; a surveillance-side type swap may shift the recordings
        // dir indirectly (when both share a volume) or alter availability.
        // Re-arm the index defensively. Best-effort.
        try {
            notifyRecordingsIndexOfStorageChange("set-surveillance-storage-type");
            logInfo("setSurveillanceStorageType: re-armed RecordingsIndex for type=" + type);
        } catch (Throwable t) {
            logWarn("setSurveillanceStorageType: RecordingsIndex re-arm failed: " + t.getMessage());
        }
        markStorageDirty();  // idle gate: config-side scope change (see setRecordingsStorageType)
        return true;
        } // end synchronized(configChangeLock) — FIX audit R8 LOW
        } finally { mountLock.unlock(); } // lock order mountLock -> configChangeLock
    }

    /**
     * Set trips storage type (INTERNAL or SD_CARD).
     * Does NOT call autoEnableCdrCleanup() — trip files are small and don't compete with BYD dashcam space.
     * @param type The storage type to use
     * @return true if successfully changed, false if SD card not available
     */
    public boolean setTripsStorageType(StorageType type) {
        // FIX (audit R8, LOW): peer setter — share configChangeLock with
        // setRecordingsStorageType / setSurveillanceStorageType.
        // LOCK ORDER (mountLock → configChangeLock): see setRecordingsStorageType.
        mountLock.lock();  // lock order mountLock -> configChangeLock
        try {
        synchronized (configChangeLock) {
        if (!ensureExternalAvailable(type, "trips")) return false;

        tripsStorageType = type;
        // FIX (audit, MEDIUM): only DOWN-clamp on a genuinely positive live
        // StatFs read — see setRecordingsStorageType for the full rationale.
        long liveTotal = liveVolumeTotalBytes(type);
        if (liveTotal > 0) {
            // Reuse the single guard-clearing read; getEffectiveMaxLimitMb(type)
            // would do a second StatFs read that can race to 0 and collapse to
            // internal's ~8GB ceiling (see setRecordingsStorageType).
            tripsLimitMb = tripsLimitMb == 0 ? 0 : Math.max(MIN_LIMIT_MB, Math.min(volumeCeilingMb(liveTotal), tripsLimitMb));
        }
        updateActiveDirectories();
        saveConfig();
        logInfo("Trips storage type set to: " + type);

        // Re-arm the volume watchdog so a trips-only external choice still
        // gets remount coverage during ACC=ON. Idempotent + self-gating.
        try {
            startSdCardWatchdog();
            logInfo("setTripsStorageType: volume watchdog re-armed for type=" + type);
        } catch (Throwable t) {
            logWarn("setTripsStorageType: could not re-arm volume watchdog: " + t.getMessage());
        }

        // FIX (audit R8, MEDIUM): symmetric with setRecordingsStorageType.
        // Trips don't live in the recordings tree directly, but a type
        // swap that changes mount availability can affect peer dirs;
        // refresh the index so derived availability views stay coherent.
        try {
            notifyRecordingsIndexOfStorageChange("set-trips-storage-type");
            logInfo("setTripsStorageType: re-armed RecordingsIndex for type=" + type);
        } catch (Throwable t) {
            logWarn("setTripsStorageType: RecordingsIndex re-arm failed: " + t.getMessage());
        }
        markStorageDirty();  // idle gate: config-side scope change (see setRecordingsStorageType)
        return true;
        } // end synchronized(configChangeLock) — FIX audit R8 LOW
        } finally { mountLock.unlock(); } // lock order mountLock -> configChangeLock
    }

    /**
     * Helper: ensure the requested external volume is available before we
     * accept a storage-type change. INTERNAL is always OK. SD/USB get a
     * mount attempt; refusing the change is preferable to silently writing
     * to internal under a label that says "SD card".
     */
    private boolean ensureExternalAvailable(StorageType type, String label) {
        if (type == StorageType.SD_CARD && sdCardFormatActive) {
            logWarn("Cannot switch " + label + " to SD during format/recovery");
            return false;
        }
        if (type == StorageType.SD_CARD) {
            if (sdCardAvailable) return true;
            logInfo("SD card not available, attempting to mount for " + label + "...");
            if (!ensureSdCardMounted(true)) {
                logWarn("Cannot set " + label + " to SD card - mount failed");
                return false;
            }
            return true;
        }
        if (type == StorageType.USB) {
            if (usbAvailable) return true;
            logInfo("USB not available, attempting to mount for " + label + "...");
            if (!ensureUsbMounted(true)) {
                logWarn("Cannot set " + label + " to USB - mount failed");
                return false;
            }
            return true;
        }
        return true;  // INTERNAL
    }
    
    /**
     * SOTA: Auto-enable CDR (BYD dashcam) cleanup when Overdrive uses SD card.
     * This ensures Overdrive always has space by cleaning up old dashcam files.
     */
    private void autoEnableCdrCleanup() {
        try {
            ExternalStorageCleaner cleaner = ExternalStorageCleaner.getInstance();
            if (!cleaner.isEnabled() && !cleaner.wasTurnedOffByUser() && cleaner.isSdCardAvailable()) {
                // Calculate recommended reserved space based on our limits
                long totalNeeded = 0;
                if (recordingsStorageType == StorageType.SD_CARD) {
                    totalNeeded += recordingsLimitMb;
                }
                if (surveillanceStorageType == StorageType.SD_CARD) {
                    totalNeeded += surveillanceLimitMb;
                }
                // Add 20% buffer
                long reservedMb = Math.max(2048, (long)(totalNeeded * 1.2));
                
                cleaner.setReservedSpaceMb(reservedMb);
                cleaner.setEnabled(true);
                logInfo("Auto-enabled CDR cleanup with " + reservedMb + "MB reserved for Overdrive");
            }
        } catch (Exception e) {
            logWarn("Could not auto-enable CDR cleanup: " + e.getMessage());
        }
    }
    
    // ==================== Volume Info ====================

    public boolean isSdCardAvailable() {
        return sdCardAvailable;
    }

    public String getSdCardPath() {
        return sdCardPath;
    }

    /** Record only a new UUID verified mounted on the same SD public volume. */
    public void rememberFormattedSdUuid(String uuid) {
        if (uuid != null && uuid.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
                && !"null".equalsIgnoreCase(uuid)) learnSdUuid(uuid);
    }

    // Guard only SD remounts and selection while an SD format/recovery runs.
    // Does not hold mountLock across vold, allowing USB and config operations.
    private volatile boolean sdCardFormatActive;

    /** Caller holds the short mount lock when starting a format or recovery. */
    public void setSdCardFormatActive(boolean active) {
        sdCardFormatActive = active;
    }

    /** Serialize short SD preflight checks against mount/discovery. */
    public boolean acquireSdCardFormatLock() {
        try {
            return mountLock.tryLock(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Release the lock acquired by {@link #acquireSdCardFormatLock()}. */
    public void releaseSdCardFormatLock() {
        if (mountLock.isHeldByCurrentThread()) mountLock.unlock();
    }

    public boolean isUsbAvailable() {
        return usbAvailable;
    }

    public String getUsbPath() {
        return usbPath;
    }

    /**
     * ACC-ON active remount of the configured external volume(s).
     *
     * <p>BYD unmounts the USB-bridged SD (SCSI major 8) across the ACC-off→on
     * wake — the reader's power rail follows AP/display wake, so the USB bus
     * re-enumerates and the card drops for the first several seconds of the
     * drive (see project_sd_drop_safezone_no_pipeline). The ACC-OFF handler
     * force-remounts (CameraDaemon ~3708), but historically the ACC-ON handler
     * did NOT — it left recovery entirely to the free-running 15s VolumeWatchdog,
     * which needs TWO consecutive failed ticks (the two-strikes anti-flap rule)
     * before it even attempts a remount, and that remount then races the
     * documented 4-15s slow-mount tail of a re-powering bridged reader. Net: a
     * 30s+ window where the card reads "not detected" with the car ON — exactly
     * the user-reported symptom. This mirrors the ACC-OFF force-remount so the
     * card is actively driven back at wake instead of waited on.
     *
     * <p>Only touches a volume class that a storage type is actually configured
     * for (raw configured type — the getters return the un-normalized field, so
     * a card that is currently unmounted still reports SD_CARD here). No-ops
     * fully when everything is on INTERNAL. force=true so a stale
     * mounted-but-dead handle is torn down and re-established.
     *
     * <p>Resets the two-strikes watchdog counters + one-shot internal-fallback
     * latches so a successful remount here is treated as a clean session (a
     * later drop re-runs the watchdog's recovery once more) and the watchdog
     * doesn't immediately re-log a stale failure streak.
     *
     * <p>A volume that mounts is then write-tested: after a parked night a card
     * can answer statfs while every open returns EIO, and only the drive's first
     * clip would have found out (#2551). One that came online under a minute ago
     * keeps the usual settle rule: a refusal latches it only if it persists. One that is
     * only slow to answer at wake is left alone; the first clip still reports a real hang.
     *
     * <p>Blocking (up to the per-class mount ceiling, plus the bounded write
     * test) — callers on a latency-sensitive path (the ACC-ON
     * handler) MUST invoke this off-thread; the ACC-OFF handler already blocks on
     * the equivalent call so the cost is well-characterised.
     *
     * @return true if every configured external class is mounted afterwards.
     */
    public boolean remountExternalOnAccOn() {
        boolean anyOnSd  = surveillanceStorageType == StorageType.SD_CARD ||
                           recordingsStorageType   == StorageType.SD_CARD ||
                           tripsStorageType        == StorageType.SD_CARD;
        boolean anyOnUsb = surveillanceStorageType == StorageType.USB ||
                           recordingsStorageType   == StorageType.USB ||
                           tripsStorageType        == StorageType.USB;
        if (!anyOnSd && !anyOnUsb) {
            return true;  // all-internal: nothing bridged to re-power
        }

        boolean ok = true;
        if (anyOnSd) {
            // NB: intentionally NO isSdCardPhysicallyPresent() fast-out here. On
            // the SCSI/USB-bridged readers this fix targets, that probe is
            // documented UNRELIABLE (it never surfaces under /sys/class/mmc_host,
            // and sys.byd.isSDExist can read 'false' for a seated bridged card —
            // see isSdCardPhysicallyPresent's own caveats and
            // project_sd_drop_safezone_no_pipeline). Gating on it would skip the
            // remount for exactly the hardware that needs it — self-defeating. The
            // cost of an unconditional attempt when the slot is genuinely empty is
            // ~4s of bounded shell forks, once per real ACC-ON edge (CAS-guarded,
            // not per heartbeat), matching the equally-ungated ACC-OFF branch.
            logInfo("ACC ON: force-remounting SD card (bridged reader may have dropped across wake)...");
            unreadableSdRetry.requestNow();
            boolean sdOk = ensureSdCardMounted(true, true);
            if (sdOk) {
                // Clean session: clear the anti-flap streak + one-shot recovery
                // latch so the watchdog doesn't re-log a stale failure count and
                // a later drop re-runs its internal-fallback recovery once more.
                sdWatchdogConsecutiveFailures = 0;
                sdFallbackRecoveryDone = false;
                if (isWriteFaulted(StorageType.SD_CARD)) {
                    logWarn("ACC ON: SD card is mounted but still refuses writes (" + sdCardPath + ")");
                    retestWriteFaultNow(StorageType.SD_CARD);
                } else if (!reportWriteFault(sdCardRecordingsDir, false)) {  // true = latched, already logged
                    logInfo("ACC ON: SD card remounted (" + sdCardPath + ")");
                }
            } else {
                logWarn("ACC ON: SD remount failed — VolumeWatchdog will keep retrying, using internal until it lands");
            }
            ok &= sdOk;
        }
        if (anyOnUsb) {
            logInfo("ACC ON: force-remounting USB drive (bridged reader may have dropped across wake)...");
            boolean usbOk = ensureUsbMounted(true);
            if (usbOk) {
                usbWatchdogConsecutiveFailures = 0;
                usbFallbackRecoveryDone = false;
                if (isWriteFaulted(StorageType.USB)) {
                    logWarn("ACC ON: USB drive is mounted but still refuses writes (" + usbPath + ")");
                    retestWriteFaultNow(StorageType.USB);
                } else if (!reportWriteFault(usbRecordingsDir, false)) {
                    logInfo("ACC ON: USB drive remounted (" + usbPath + ")");
                }
            } else {
                logWarn("ACC ON: USB remount failed — VolumeWatchdog will keep retrying, using internal until it lands");
            }
            ok &= usbOk;
        }

        // Re-arm dirs + recordings index so a freshly-remounted card is visible
        // to the HTTP server / events UI immediately, not on the next periodic
        // reconcile. ensureVolumeMounted already calls initXxxDirectories +
        // updateActiveDirectories on success, but call updateActiveDirectories
        // once more defensively (idempotent) to cover the failure branch's
        // fall-back-to-internal path, then poke the index.
        updateActiveDirectories();
        notifyRecordingsIndexOfStorageChange("ACC-ON remount");
        return ok;
    }
    
    // ==================== All Storage Locations (for scanning) ====================
    
    /**
     * Get ALL directories that may contain recordings of a given type.
     * Returns the active (configured) directory first, then any alternate locations
     * where files may exist (e.g., internal when SD card is active, or vice versa).
     * 
     * This is the single source of truth for multi-location scanning.
     * Callers should iterate all returned directories to find all files.
     */
    public List<File> getAllRecordingsDirs() {
        return RecordingDirectoryRegistry.recordings(
            recordingsDir, internalRecordingsDir, sdCardRecordingsDir, usbRecordingsDir);
    }

    public List<File> getAllSurveillanceDirs() {
        return RecordingDirectoryRegistry.surveillance(
            surveillanceDir, internalSurveillanceDir, sdCardSurveillanceDir, usbSurveillanceDir);
    }

    public List<File> getAllProximityDirs() {
        return RecordingDirectoryRegistry.proximity(
            proximityDir, internalProximityDir, sdCardProximityDir, usbProximityDir);
    }

    public List<File> getAllTripsDirs() {
        return getAllDirsForType(tripsDir, internalTripsDir, sdCardTripsDir, usbTripsDir);
    }

    /** Active-first rank used only to resolve legacy filename-only requests. */
    public int getRecordingRootRank(File file) {
        if (file == null) return 100;
        String path = file.getAbsolutePath();
        List<File> roots = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (List<File> category : java.util.Arrays.asList(
                getAllRecordingsDirs(), getAllSurveillanceDirs(), getAllProximityDirs())) {
            for (File root : category) {
                if (root != null && seen.add(root.getAbsolutePath())) roots.add(root);
            }
        }
        for (int rank = 0; rank < roots.size(); rank++) {
            String root = roots.get(rank).getAbsolutePath();
            if (path.equals(root) || path.startsWith(root + File.separator)) return rank;
        }
        return 100;
    }

    /**
     * Bounded directory listing for callers (e.g. trip recovery) that walk a
     * possibly-FUSE-bridged SD/USB trips dir. Runs the in-process
     * {@code File.listFiles()} on a SEPARATE worker thread with a hard deadline:
     * a flaky FUSE mount mid-write does NOT return null from listFiles() — it
     * BLOCKS inside native readdir/stat indefinitely — so we must bound the call
     * itself, not just handle a null return. On timeout (or null), we abandon
     * the (possibly-stuck, daemon) worker and fall back to {@link
     * #listFilesViaShell}, which has its own 4s `ls` deadline + destroyForcibly.
     * Returns null only if both paths fail. This is what keeps a hung card from
     * stranding the recovery worker + latching its in-progress flags forever.
     */
    public File[] listTripFilesBounded(File dir) {
        if (dir == null) return null;
        final File d = dir;
        final java.util.concurrent.atomic.AtomicReference<File[]> result =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        Thread worker = new Thread(() -> {
            try { result.set(RemovableStorageFs.listFiles(d)); } catch (Throwable ignored) {}
        }, "listTripFiles-" + dir.getName());
        worker.setDaemon(true);   // never block daemon shutdown if it's wedged
        worker.start();
        try {
            worker.join(4_000);   // hard deadline, mirrors listFilesViaShell
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        File[] direct = result.get();
        if (direct != null) return direct;
        // Either listFiles is still blocked in the (abandoned) worker, or it
        // returned null — fall back to the deadline-bounded shell listing.
        return listFilesViaShell(dir);
    }

    /**
    * Same canonical roots as {@link #getAllSurveillanceDirs()} et al.
     *
     * Used by both the size accounting and the cleanup reaper so the two
     * agree about what "the surveillance pool" actually is — otherwise
     * the UI can show 800 MB used against a 500 MB limit while cleanup
     * (which only saw the active dir) thinks everything is fine.
     *
     * The flat legacy base is shared across categories, so callers use
     * {@link #namePrefixForCategory} to touch only matching files.
     */
    private List<File> getReapableDirs(String category) {
        switch (category) {
            case "recordings": {
                // Proximity shares the recordings limit, so its dirs join the
                // recordings pool. proximity_ is an auxiliary anchor prefix, so
                // the prefix gate still keeps cam_/dvr_/replay_/proximity_ in
                // and every other category's files out.
                List<File> dirs = new ArrayList<>(getAllRecordingsDirs());
                for (File d : getAllProximityDirs()) {
                    if (d != null && !containsPath(dirs, d)) dirs.add(d);
                }
                return dirs;
            }
            case "surveillance":
                return new ArrayList<>(getAllSurveillanceDirs());
            case "proximity":
                return new ArrayList<>(getAllProximityDirs());
            case "trips":
                return new ArrayList<>(getAllTripsDirs());
            default:
                return new ArrayList<>();
        }
    }

    private static boolean containsPath(List<File> dirs, File candidate) {
        String path = candidate.getAbsolutePath();
        for (File d : dirs) {
            if (d != null && d.getAbsolutePath().equals(path)) return true;
        }
        return false;
    }

    /**
     * Filename prefix that identifies media belonging to {@code category}.
     * When non-null, callers that scan multi-category directories (the
     * flat legacy base) should restrict to filenames starting with this
     * prefix so they don't reap a sibling category's files. Returns null
     * for categories whose dirs are all category-dedicated.
     */
    private static String namePrefixForCategory(String category) {
        switch (category) {
            case "recordings":  return "cam";        // cam_*, cam2_*, …
            case "surveillance": return "event_";
            case "proximity":   return "proximity_";
            default: return null;
        }
    }

    /**
     * Auxiliary filename prefixes that don't share a stem with the anchor but
     * still belong to {@code category} and must be reaped to keep the limit
     * honest. Used by the orphan-sidecar pass — these files are matched as
     * sidecars whose anchor stem is parsed by stripping the auxiliary prefix.
     *
     * <p>Surveillance: per-actor thumbnails are written as
     * {@code thumb_event_<base>_a<id>_<rel>.jpg} (SurveillanceEngineGpu:4823).
     * They don't start with {@code event_}, so the standard prefix gate
     * filters them out — without this auxiliary entry they accumulate
     * untracked.
     */
    private static String[] auxiliaryPrefixesForCategory(String category) {
        switch (category) {
            // OEM Dashcam and manual replay clips share the recordings
            // directory with cam_*. The primary prefix gate is "cam", so both
            // dedicated prefixes need to be first-class anchors for size
            // accounting and loop-recording cleanup. Proximity clips live in
            // their own dir but follow the ACC-ON recordings volume, so they
            // share the recordings pool and limit rather than a hidden cap.
            case "recordings":   return new String[]{"dvr_", "replay_", "proximity_"};
            // Per-actor JPGs are named `thumb_<anchorStem>_a<id>_<rel>.jpg`,
            // where anchorStem already includes the `event_` prefix
            // (SurveillanceEngineGpu:4815-4824 derives tmpBase from the
            // segment basename minus ".mp4"). The aux prefix must be just
            // `thumb_` — anything longer would double-count `event_` and
            // miss every actual file.
            case "surveillance": return new String[]{"thumb_"};
            default:             return new String[]{};
        }
    }

    /**
     * Returns true if {@code name} matches the category's primary prefix or
     * any auxiliary prefix. Centralizes the prefix gate so size accounting,
     * the anchor reaper, and the orphan-sidecar pass agree on which files
     * belong to a category.
     */
    private static boolean nameMatchesCategoryPrefix(String name, String primaryPrefix,
                                                     String[] auxPrefixes) {
        if (primaryPrefix != null && name.startsWith(primaryPrefix)) return true;
        for (String aux : auxPrefixes) {
            if (name.startsWith(aux)) return true;
        }
        return false;
    }

    /** The bare thumbnail prefix is narrowed by its parsed owner stem in shared roots. */
    private static boolean thumbnailMatchesCategoryPrefix(String name, String namePrefix) {
        if (namePrefix == null || !name.startsWith("thumb_")) return true;
        String ownerStem = auxOwnerStem(name, "thumb_");
        return ownerStem != null && ownerStem.startsWith(namePrefix);
    }

    /**
     * Sum primary + sidecar files across the given dirs, deduplicating by
     * filename (so a clip mirrored on internal + SD-card isn't counted twice).
     * Must match what {@link #ensureSpace} actually frees, otherwise the UI
     * reports usage past the limit while cleanup believes it's fine.
     *
     * @param category   Category key — recordings/surveillance/proximity/trips.
     * @param namePrefix If non-null, only files whose name starts with
     *                   this prefix are summed. Used when the dir set
     *                   includes the flat legacy base shared across
     *                   categories.
     */
    private long getDirectoriesTotalSize(String category, List<File> dirs, String namePrefix) {
        return scanCategoryStats(category, dirs, namePrefix).sizeBytes;
    }

    /**
     * Count bytes with the auxiliary-inclusive prefix gate, but count clips only
     * under the strict primary prefix (e.g. dvr_ clips contribute bytes, not count).
     * Both results deduplicate regular files by name, in directory order.
     */
    private CategoryStats scanCategoryStats(String category, List<File> dirs, String namePrefix) {
        String primaryExt = primaryExtensionForCategory(category);
        String[] sidecarExts = sidecarExtensionsForCategory(category);
        String[] partialExts = partialExtensionsForCategory(category);
        String[] auxPrefixes = auxiliaryPrefixesForCategory(category);

        long size = 0;
        int count = 0;
        Set<String> seen = new HashSet<>();
        for (File dir : dirs) {
            if (dir == null || !RemovableStorageFs.exists(dir) || !RemovableStorageFs.isDirectory(dir)) continue;
            File[] files = RemovableStorageFs.listFiles(dir);
            if (files == null) {
                files = listFilesViaShell(dir);
            }
            if (files == null) continue;
            for (File f : files) {
                String name = f.getName();
                if (namePrefix != null
                        && (!nameMatchesCategoryPrefix(name, namePrefix, auxPrefixes)
                        || !thumbnailMatchesCategoryPrefix(name, namePrefix))) continue;

                boolean isPrimary = name.endsWith(primaryExt);
                boolean isSidecar = false;
                boolean isPartial = false;
                if (!isPrimary) {
                    for (String ext : sidecarExts) {
                        if (name.endsWith(ext)) { isSidecar = true; break; }
                    }
                }
                if (!isPrimary && !isSidecar) {
                    for (String ext : partialExts) {
                        if (name.endsWith(ext)) { isPartial = true; break; }
                    }
                }
                if (!isPrimary && !isSidecar && !isPartial) continue;
                long length = regularFileLength(f);
                if (length < 0) continue;
                if (!seen.add(name)) continue;
                size += length;
                if (isPrimary && (namePrefix == null || name.startsWith(namePrefix))) {
                    count++;
                }
            }
        }
        return new CategoryStats(size, count);
    }

    /**
     * {@code st_size} of a regular file, or -1 when {@code f} is not one — a single
     * stat with the same follow-symlink semantics as {@code isFile()} + {@code length()}.
     */
    static long regularFileLength(File f) {
        if (RemovableStorageFs.isRouted(f)) {
            return RemovableStorageFs.isFile(f) ? RemovableStorageFs.length(f) : -1L;
        }
        try {
            java.nio.file.attribute.BasicFileAttributes attrs = java.nio.file.Files.readAttributes(
                    f.toPath(), java.nio.file.attribute.BasicFileAttributes.class);
            return attrs.isRegularFile() ? attrs.size() : -1L;
        } catch (java.io.IOException notAFile) {
            return -1L;
        } catch (RuntimeException unparseablePath) {
            return RemovableStorageFs.isFile(f) ? RemovableStorageFs.length(f) : -1L;
        }
    }
    
    /** Lower-cased entry names of {@code dir}, or null when it cannot be listed. */
    static Set<String> listLowerCaseNames(File dir) {
        File[] entries = RemovableStorageFs.listFiles(dir);
        if (entries == null) return null;
        Set<String> names = new HashSet<>(entries.length * 2);
        for (File e : entries) names.add(e.getName().toLowerCase(java.util.Locale.ROOT));
        return names;
    }

    /**
     * Bytes of the {@code stem + ext} siblings in {@code dir}. Names absent from
     * {@code dirNames} are skipped without a stat; null {@code dirNames} probes every name.
     * Lower-case matching mirrors FAT lookups, so a present sidecar is never missed.
     */
    static long sidecarBytes(File dir, String stem, String[] exts, Set<String> dirNames) {
        long total = 0;
        for (String ext : exts) {
            if (dirNames != null
                    && !dirNames.contains((stem + ext).toLowerCase(java.util.Locale.ROOT))) continue;
            long length = regularFileLength(new File(dir, stem + ext));
            if (length >= 0) total += length;
        }
        return total;
    }

    /**
     * Build a deduplicated list of directories: active first, then alternates.
     * Skips null entries and directories that match the active one.
     */
    private List<File> getAllDirsForType(File activeDir, File internalDir, File sdCardDir, File usbDir) {
        List<File> dirs = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        if (activeDir != null) {
            dirs.add(activeDir);
            seen.add(activeDir.getAbsolutePath());
        }
        if (internalDir != null && !seen.contains(internalDir.getAbsolutePath())) {
            dirs.add(internalDir);
            seen.add(internalDir.getAbsolutePath());
        }
        if (sdCardDir != null && !seen.contains(sdCardDir.getAbsolutePath())) {
            dirs.add(sdCardDir);
            seen.add(sdCardDir.getAbsolutePath());
        }
        if (usbDir != null && !seen.contains(usbDir.getAbsolutePath())) {
            dirs.add(usbDir);
            seen.add(usbDir.getAbsolutePath());
        }
        return dirs;
    }
    
    /**
     * Get available space on SD card in bytes.
     */
    public long getSdCardFreeSpace() {
        if (sdCardPath == null) return 0;
        try {
            // Verify path exists before using StatFs
            File sdDir = new File(sdCardPath);
            if (!RemovableStorageFs.exists(sdDir) || !RemovableStorageFs.isDirectory(sdDir)) {
                logDebug("SD card path not accessible: " + sdCardPath);
                return 0;
            }
            return RemovableStorageFs.statFsAvailableBytes(sdCardPath);
        } catch (Exception e) {
            logWarn("Could not get SD card free space: " + e.getMessage());
            return 0;
        }
    }
    
    /**
     * Get total space on SD card in bytes.
     */
    public long getSdCardTotalSpace() {
        if (sdCardPath == null) return 0;
        try {
            // Verify path exists before using StatFs
            File sdDir = new File(sdCardPath);
            if (!RemovableStorageFs.exists(sdDir) || !RemovableStorageFs.isDirectory(sdDir)) {
                return 0;
            }
            return RemovableStorageFs.statFsTotalBytes(sdCardPath);
        } catch (Exception e) {
            return 0;
        }
    }
    
    /**
     * Get available space on internal storage in bytes.
     */
    public long getInternalFreeSpace() {
        try {
            StatFs stat = new StatFs(INTERNAL_BASE_DIR);
            return stat.getAvailableBytes();
        } catch (Exception e) {
            logWarn("Could not get internal free space: " + e.getMessage());
            return 0;
        }
    }
    
    /**
     * Get total space on internal storage in bytes.
     */
    public long getInternalTotalSpace() {
        try {
            StatFs stat = new StatFs(INTERNAL_BASE_DIR);
            return stat.getTotalBytes();
        } catch (Exception e) {
            return 0;
        }
    }
    
    /**
     * Refresh SD card AND USB detection and update directories.
     * Call this when either volume may have been inserted/removed.
     * (Kept under the historical name for callers that still reference it.)
     */
    public void refreshSdCard() {
        discoverVolumes();
        initSdCardDirectories();
        initUsbDirectories();
        updateActiveDirectories();
        reclampLimitsToMountedCeilings();
        logInfo("Volume refresh complete. SD=" + sdCardAvailable + ", USB=" + usbAvailable);
    }

    private final java.util.concurrent.atomic.AtomicBoolean asyncRefreshInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * {@link #refreshSdCard()} on a background thread, at most one at a time. For read
     * paths (settings GETs): the refresh can wait on mountLock for a whole remount
     * cascade, so the response uses the current snapshot and the next poll sees the
     * result.
     */
    public void refreshSdCardAsync() {
        if (!asyncRefreshInFlight.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try {
                refreshSdCard();
            } catch (Throwable th) {
                logWarn("Async volume refresh failed: " + th.getMessage());
            } finally {
                asyncRefreshInFlight.set(false);
            }
        }, "VolumeRefreshAsync");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Re-clamp persisted limits DOWN to the now-mounted external volume's real ceiling.
     * Shrink-or-hold only (see {@link #reclampTargetMb}): when the persisted limit exceeds
     * the mounted card's ceiling (a larger card was swapped for a smaller one, or an
     * oversized value was persisted while the card was absent — loadConfig/the setters
     * clamp through loadTimeCeilingMb, which does not cap a limit for an unmounted
     * external), this shrinks it to the real ceiling so the slider max and the enforced
     * limit match the actual capacity and the card can't fill to physical-full. A limit at
     * or below the card ceiling (the user's deliberate choice) is left untouched — reclamp
     * never grows a configured limit (that would discard the user's retention cap on every
     * routine USB-rail/FUSE remount). Persists only if something changed. Cheap; safe to
     * call on every remount.
     */
    private void reclampLimitsToMountedCeilings() {
        try {
            // Serialize against the limit setters and storage-type setters: all four
            // *LimitMb fields are static long and were read-modify-written here with no
            // lock, while a concurrent set*LimitMb / set*StorageType on the HTTP pool
            // wrote the same fields. A card-insert remount (this is now called on the
            // extra remount-success paths, exactly the window a user adjusts limits)
            // could interleave with a limit save → lost update durably corrupts the
            // PERSISTED + UI-displayed limit. configChangeLock is the shared monitor the
            // setters already hold, so taking it here makes the whole RMW atomic w.r.t.
            // them. (saveConfig's synchronized(this) only serializes JSON assembly, not
            // these field mutations.)
            synchronized (configChangeLock) {
                long r = reclampTargetMb(recordingsStorageType,   recordingsLimitMb);
                long s = reclampTargetMb(surveillanceStorageType, surveillanceLimitMb);
                long p = reclampTargetMb(recordingsStorageType, proximityLimitMb);  // proximity follows recordings (ACC-ON) volume
                long t = reclampTargetMb(tripsStorageType,        tripsLimitMb);
                // reclampTargetMb preserves a large external limit while UNMOUNTED (no
                // shrink against an absent card) AND while a still-mounted card returns a
                // transient StatFs 0 (FUSE/vold mid-remount hiccup). Only a genuine
                // mounted card with a positive live total down-clamps an oversized value
                // (smaller-swap) to the card's real ceiling; a configured limit at/below
                // the ceiling is held, never grown.
                boolean changed = (r != recordingsLimitMb) || (s != surveillanceLimitMb)
                               || (p != proximityLimitMb) || (t != tripsLimitMb);
                recordingsLimitMb = r;
                surveillanceLimitMb = s;
                proximityLimitMb = p;
                tripsLimitMb = t;
                if (changed) saveConfig();
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Get available space on USB drive in bytes.
     */
    public long getUsbFreeSpace() {
        if (usbPath == null) return 0;
        try {
            File d = new File(usbPath);
            if (!RemovableStorageFs.exists(d) || !RemovableStorageFs.isDirectory(d)) return 0;
            return RemovableStorageFs.statFsAvailableBytes(usbPath);
        } catch (Exception e) {
            logWarn("Could not get USB free space: " + e.getMessage());
            return 0;
        }
    }

    /**
     * Get total space on USB drive in bytes.
     */
    public long getUsbTotalSpace() {
        if (usbPath == null) return 0;
        try {
            File d = new File(usbPath);
            if (!RemovableStorageFs.exists(d) || !RemovableStorageFs.isDirectory(d)) return 0;
            return RemovableStorageFs.statFsTotalBytes(usbPath);
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Effective max-limit ceiling in MB for the requested storage type.
     *
     * Pulled live from StatFs each call so card swaps and capacity changes
     * reflect immediately in the slider — but capped per-category at
     * PER_CATEGORY_SHARE of the volume so the four categories sharing a
     * single FS can't overcommit it 4x.
     *
     * When the requested SD/USB volume is unmounted, falls back to the
     * INTERNAL ceiling rather than the absurd MAX_LIMIT_MB_FALLBACK
     * sentinel — the runtime fall-back path lands writes on internal,
     * so capping at internal's true total stops the user from persisting
     * a 100GB limit against a missing 32GB stick. INTERNAL itself
     * returning <=0 (StatFs literally unreadable) keeps the sentinel.
     *
     * <p>The ceiling is the FULL usable volume (total − {@link #VOLUME_HEADROOM_MB}),
     * NOT a per-category fraction — the per-category /N share was removed (see the
     * note where PER_CATEGORY_SHARE used to be declared).
     */
    /**
     * Live total-bytes of the volume for {@code type}, straight from StatFs.
     * Returns 0 if the read throws or the volume is currently unreadable.
     *
     * <p>Used by the storage-type setters to distinguish a real smaller-volume
     * SWAP (live &gt; 0 → down-clamp the persisted limit) from a transient
     * FUSE/vold hiccup (live == 0 → leave the limit intact). Unlike
     * {@link #getEffectiveMaxLimitMb}, this never substitutes internal's ceiling
     * for an unreadable external — a 0 here means "don't shrink", not "8GB".
     */
    private long liveVolumeTotalBytes(StorageType type) {
        switch (type) {
            case SD_CARD: return getSdCardTotalSpace();
            case USB:     return getUsbTotalSpace();
            case INTERNAL:
            default:      return getInternalTotalSpace();
        }
    }

    public long getEffectiveMaxLimitMb(StorageType type) {
        long totalBytes;
        switch (type) {
            case SD_CARD: totalBytes = sdCardAvailable ? getSdCardTotalSpace() : 0; break;
            case USB:     totalBytes = usbAvailable    ? getUsbTotalSpace()    : 0; break;
            case INTERNAL:
            default:      totalBytes = getInternalTotalSpace(); break;
        }
        if (totalBytes <= 0) {
            if (type == StorageType.INTERNAL) return MAX_LIMIT_MB_FALLBACK;
            // Unmounted SD/USB: clamp to internal volume's FULL ceiling so a save
            // while the volume is missing can't persist a value larger than
            // the fallback target can ever hold.
            long internalBytes = getInternalTotalSpace();
            if (internalBytes <= 0) return MAX_LIMIT_MB_FALLBACK;
            return volumeCeilingMb(internalBytes);
        }
        return volumeCeilingMb(totalBytes);
    }

    /**
     * Full usable ceiling (MB) for a volume of {@code totalBytes}: the whole
     * volume minus {@link #VOLUME_HEADROOM_MB} of ENOSPC headroom, floored at
     * {@link #MIN_LIMIT_MB}. No per-category division — one category may be
     * configured up to (nearly) the whole disk.
     */
    private long volumeCeilingMb(long totalBytes) {
        long usableMb = (totalBytes / 1024L / 1024L) - VOLUME_HEADROOM_MB;
        return usableMb <= MIN_LIMIT_MB ? MIN_LIMIT_MB : usableMb;
    }

    /**
     * Clamp ceiling (MB) used by loadConfig and the limit setters for a configured
     * storage type. Same as {@link #getEffectiveMaxLimitMb} EXCEPT that an external
     * volume of unknown size yields {@link #UNMOUNTED_EXTERNAL_CEILING_MB}, which is above any
     * real card, so a persisted external limit is kept as is while the card is absent
     * (there is no upward re-clamp on remount). When the external IS mounted we use the
     * real ceiling, so a genuine card SWAP to a smaller volume is still clamped.
     * Runtime enforcement stays bounded by {@link #effectiveReapLimitBytes} during a
     * fallback and by {@link #activeExternalReapLimitBytes} on the mounted card.
     */
    private long loadTimeCeilingMb(StorageType type) {
        if (type == StorageType.INTERNAL) return getEffectiveMaxLimitMb(StorageType.INTERNAL);
        boolean mounted = (type == StorageType.SD_CARD) ? sdCardAvailable
                        : (type == StorageType.USB) ? usbAvailable : false;
        // A mounted card can read as 0 bytes for a moment: its size is unknown then, too.
        long totalBytes = mounted ? liveVolumeTotalBytes(type) : 0;
        return totalBytes > 0 ? volumeCeilingMb(totalBytes) : UNMOUNTED_EXTERNAL_CEILING_MB;
    }

    /**
     * Re-clamp ceiling (MB) for {@link #reclampLimitsToMountedCeilings}, honoring the
     * SAME transient-zero guard the storage-type setters use ({@code liveTotal > 0}).
     *
     * <p>{@link #getEffectiveMaxLimitMb} is unsafe to down-clamp against here: it
     * collapses to internal's ~8GB
     * ceiling whenever the live StatFs read returns 0 (a FUSE/vold hiccup mid-remount)
     * even though the card is still mounted. reclamp persists its result via
     * saveConfig() and only ever GROWS back via min(realCeiling, current) — so a
     * single transient zero would permanently shrink a valid external limit to ~8GB
     * and then drive the reaper to delete the SD/USB archive down to that size.
     * Treating a 0 live total as "don't shrink" (return the current limit, an effective
     * no-op through the caller's min) leaves the persisted limit intact until a real
     * positive read confirms the actual capacity. A genuine smaller card SWAP still
     * reads live &gt; 0 and clamps correctly; runtime over-fill on a transient zero
     * stays bounded by {@link #effectiveReapLimitBytes}/{@link #activeExternalReapLimitBytes}.
     */
    private long reclampCeilingMb(StorageType type, long currentLimitMb) {
        if (type == StorageType.INTERNAL) return getEffectiveMaxLimitMb(StorageType.INTERNAL);
        boolean mounted = (type == StorageType.SD_CARD) ? sdCardAvailable
                        : (type == StorageType.USB) ? usbAvailable : false;
        if (!mounted) return currentLimitMb; // unmounted: capacity unknown, keep the persisted limit
        long liveTotal = liveVolumeTotalBytes(type);
        if (liveTotal <= 0) return currentLimitMb; // mounted but transient StatFs 0: don't shrink
        // Reuse the read that just passed the guard — do NOT call getEffectiveMaxLimitMb(type),
        // which performs its OWN fresh StatFs read that can race to 0 on a flaky FUSE mount
        // (read#1 positive, read#2 zero) and collapse to internal's ~8GB ceiling, persisting an
        // irreversible shrink + mass-reap of the external archive (the round-3 data-loss bug).
        // volumeCeilingMb(liveTotal) is exactly the transform getEffectiveMaxLimitMb applies for
        // a positive total, computed from the single value that cleared the transient-zero guard.
        return volumeCeilingMb(liveTotal);
    }

    /**
     * Resolve the new persisted limit (MB) for {@link #reclampLimitsToMountedCeilings}.
     *
     * <p>SHRINK-OR-HOLD ONLY: {@code min(reclampCeilingMb, current)}, floored at MIN. This
     * preserves a deliberately-small user limit (it's at/below the card ceiling, so {@code
     * min} keeps it) and still down-clamps an OVERSIZED persisted limit to the card's real
     * ceiling when a smaller card is mounted, while holding the limit when the card is
     * unmounted or reads a transient StatFs 0. The same {@code min(ceiling, current)} contract is
     * used by loadConfig, the limit setters, and the storage-type setters — reclamp must
     * not be the lone path that diverges.
     *
     * <p>The "Up" recovery once enumerated in the class doc (grow a limit an older build
     * stale-shrank to internal's ~8GB ceiling back toward the card's capacity) was REMOVED:
     * a bare persisted {@code *LimitMb} carries no provenance, so the adopt-the-ceiling
     * implementation could not tell a sentinel-corrupted value from an intentional small
     * user choice and grew EVERY external limit below the card ceiling up to physical-full
     * on each routine USB-rail/FUSE remount, destroying + persisting over the user's choice
     * within one ACC cycle. Honoring the configured retention cap outweighs auto-recovering
     * the rare stale-shrunk case; a user who wants more capacity can simply raise the limit.
     */
    private long reclampTargetMb(StorageType type, long currentLimitMb) {
        long ceiling = reclampCeilingMb(type, currentLimitMb);
        return currentLimitMb == 0 ? 0 : Math.max(MIN_LIMIT_MB, Math.min(ceiling, currentLimitMb));
    }

    /**
     * Runtime EFFECTIVE retention limit (MB) for a category whose configured
     * limit is {@code configuredMb}, given the volume writes are ACTUALLY landing
     * on right now ({@code activeType}). Returns {@code min(configuredMb,
     * fullCeiling(activeType))}, floored at {@link #MIN_LIMIT_MB}.
     *
     * <p>This is the heart of the fallback fix. The persisted/displayed
     * {@code *LimitMb} is the user's configured number on their chosen (usually
     * external) volume and is NEVER rewritten. But when an external volume is
     * full/absent and recording falls back to internal, enforcing that
     * external-sized number (e.g. 100 GB) as the reaper target on an 8 GB internal
     * means the reaper never fires and internal fills to physical-full — the exact
     * "recording lost on fallback" bug. Clamping the ENFORCED target to what the
     * active volume can physically hold bounds internal correctly while changing
     * nothing the user sees. When the external returns, {@code activeType} flips
     * back and the clamp evaporates — the configured number is honored again on the
     * volume that can hold it.
     */
    private long effectiveReapLimitMb(StorageType activeType, long configuredMb) {
        if (configuredMb == 0) return 0; // No Limit: physical-volume emergency cleanup still applies.
        long ceiling = getEffectiveMaxLimitMb(activeType);
        return Math.max(MIN_LIMIT_MB, Math.min(configuredMb, ceiling));
    }

    /** Bytes form of {@link #effectiveReapLimitMb}. */
    private long effectiveReapLimitBytes(StorageType activeType, long configuredMb) {
        return effectiveReapLimitMb(activeType, configuredMb) * 1024L * 1024L;
    }

    /**
     * Runtime EFFECTIVE retention limit (bytes) for a category whose writes are
     * ACTUALLY landing on a mounted EXTERNAL volume ({@code activeType} is SD/USB,
     * active == configured, no internal fallback). Returns {@code min(configuredMb,
     * liveCeiling(activeType))} in bytes, where the ceiling is the volume's LIVE
     * total minus {@link #VOLUME_HEADROOM_MB}.
     *
     * <p>WHY NOT {@link #effectiveReapLimitBytes}: that path routes through
     * {@link #getEffectiveMaxLimitMb}, which substitutes INTERNAL's (smaller)
     * ceiling whenever the external StatFs transiently reads 0 — on a FUSE hiccup
     * that would shrink the SD target to ~8 GB and over-reap a large card. Here we
     * read {@link #liveVolumeTotalBytes} and treat a 0/unreadable result as
     * "don't shrink" (return the configured limit untouched this pass), so a
     * momentary vold/FUSE stall never triggers a spurious mass-delete on the card.
     * The clamp only bites once StatFs reports the card's real (smaller) capacity —
     * exactly when an oversized persisted limit would otherwise let the card
     * fill to physical-full.
     */
    private long activeExternalReapLimitBytes(StorageType activeType, long configuredMb) {
        if (configuredMb == 0) return 0; // No Limit: do not apply category retention.
        long configuredBytes = configuredMb * 1024L * 1024L;
        long totalBytes = liveVolumeTotalBytes(activeType);
        if (totalBytes <= 0) {
            // Transient StatFs zero — don't shrink the target on a hiccup.
            return configuredBytes;
        }
        long ceilingBytes = volumeCeilingMb(totalBytes) * 1024L * 1024L;
        long minBytes = MIN_LIMIT_MB * 1024L * 1024L;
        return Math.max(minBytes, Math.min(configuredBytes, ceilingBytes));
    }

    // ── Per-category resolvers for the active-volume retention scoping ──────────
    // These let the single chokepoint in ensureSpace() resolve, for any category,
    // (a) the volume writes are CURRENTLY landing on, (b) the user's CONFIGURED
    // volume, and (c) the configured MB limit — without each of the ~16 reap call
    // sites needing to know about fallback. Proximity rides RECORDINGS' storage type
    // AND its MB limit (it is an ACC-ON capture, like the dashcam), so its clips are
    // accounted and reaped inside the recordings pool rather than a separate budget.
    // This comment used to say SURVEILLANCE, which contradicted the two resolvers
    // directly below it and matched a clamp in setSurveillanceStorageType that was
    // shrinking proximity against the wrong volume's ceiling.

    private StorageType activeTypeForCategory(String category) {
        switch (category) {
            case "recordings":   return getActiveRecordingsStorageType();   // ENOSPC-aware (mounted-but-full → INTERNAL)
            case "surveillance": return getActiveSurveillanceStorageType();
            case "proximity":    return isWriteFaulted(recordingsStorageType)
                                        ? StorageType.INTERNAL  // follows the write-fault redirect, not ENOSPC
                                        : normalizeStorageType(recordingsStorageType);  // proximity follows recordings (ACC-ON) volume; plain mount-based (no ENOSPC redirect of its own)
            case "trips":        return getActiveTripsStorageType();
            default:             return StorageType.INTERNAL;
        }
    }

    private StorageType configuredTypeForCategory(String category) {
        switch (category) {
            case "recordings":   return recordingsStorageType;
            case "surveillance": return surveillanceStorageType;
            case "proximity":    return recordingsStorageType;  // proximity follows recordings (ACC-ON) volume
            case "trips":        return tripsStorageType;
            default:             return StorageType.INTERNAL;
        }
    }

    private long configuredLimitMbForCategory(String category) {
        switch (category) {
            case "recordings":   return recordingsLimitMb;
            case "surveillance": return surveillanceLimitMb;
            // Proximity bytes are accounted inside the recordings pool, so it
            // reports the recordings cap rather than a second hidden budget.
            case "proximity":    return recordingsLimitMb;
            case "trips":        return tripsLimitMb;
            default:             return DEFAULT_RECORDINGS_LIMIT_MB;
        }
    }

    /** True when a category's writes have fallen back from a configured EXTERNAL
     *  volume onto internal (external full/absent) — the condition under which the
     *  reaper, the size accounting, and the encoder-busy defer gate must all switch
     *  to the internal-scoped pool + effective (clamped) limit instead of the
     *  combined cross-volume pool + raw external limit. Single source of truth so
     *  the gate decisions can't disagree with {@link #ensureSpace}'s own rescoping. */
    private boolean isFallbackActiveForCategory(String category) {
        return activeTypeForCategory(category) == StorageType.INTERNAL
            && configuredTypeForCategory(category) != StorageType.INTERNAL;
    }

    /** The byte size to compare against the limit when deciding whether a reap is
     *  needed — the INTERNAL-scoped pool during a fallback (so the full external
     *  archive doesn't inflate the number and make a near-full internal look fine),
     *  else the normal combined-pool size. Matches the pool {@link #ensureSpace}
     *  actually reaps.
     *
     *  <p>Normal mode delegates to each category's regular size source so we don't
     *  regress any caching — notably {@link #getTripsSize()} prefers a sub-ms H2
     *  {@code SUM(size_bytes)} query over a multi-minute FUSE walk. The internal-scoped
     *  fallback branch must use the raw {@link #getDirectoriesTotalSize} walk because
     *  the cached whole-pool sums span all volumes and wouldn't match internal-only. */
    private long scopedSizeForCategory(String category) {
        java.util.concurrent.atomic.AtomicLong changeSeq = poolChangeSeq.get(category);
        if (changeSeq == null) return measureScopedSize(category);
        // Signals and scope are sampled BEFORE the walk, so a change that lands
        // mid-walk always forces the next call to measure again.
        long seqAtStart = changeSeq.get();
        String scope = enforcementScope(category);
        long now = statClockMs();
        synchronized (enforcementSizes) {
            EnforcementSize memo = enforcementSizes.get(category);
            if (memo != null && memo.seq == seqAtStart && memo.scope.equals(scope)
                    && now - memo.atMs >= 0 && now - memo.atMs < ENFORCEMENT_SIZE_MAX_AGE_MS) {
                return memo.bytes;
            }
        }
        long bytes = measureScopedSize(category);
        synchronized (enforcementSizes) {
            enforcementSizes.put(category, new EnforcementSize(bytes, seqAtStart, scope, now));
        }
        return bytes;
    }

    // Gate-only memo: ensureSpace always re-measures before it deletes anything.
    private static final long ENFORCEMENT_SIZE_MAX_AGE_MS = 5 * 60_000L;
    private static final String[] MEASURED_POOLS = {"recordings", "surveillance", "proximity"};
    private final java.util.Map<String, java.util.concurrent.atomic.AtomicLong> poolChangeSeq = newPoolChangeSeq();
    private final java.util.Map<String, EnforcementSize> enforcementSizes = new java.util.HashMap<>();

    private static java.util.Map<String, java.util.concurrent.atomic.AtomicLong> newPoolChangeSeq() {
        java.util.Map<String, java.util.concurrent.atomic.AtomicLong> m = new java.util.HashMap<>();
        for (String pool : MEASURED_POOLS) m.put(pool, new java.util.concurrent.atomic.AtomicLong());
        return m;
    }

    private static final class EnforcementSize {
        final long bytes;
        final long seq;
        final String scope;
        final long atMs;

        EnforcementSize(long bytes, long seq, String scope, long atMs) {
            this.bytes = bytes;
            this.seq = seq;
            this.scope = scope;
            this.atMs = atMs;
        }
    }

    /** What the measurement depends on besides file contents: fallback scoping, dirs, mounts. */
    private String enforcementScope(String category) {
        StringBuilder sb = new StringBuilder(isFallbackActiveForCategory(category) ? "fallback" : "normal");
        for (File dir : getReapableDirs(category)) {
            if (dir == null) continue;
            sb.append('|').append(dir.getAbsolutePath()).append(RemovableStorageFs.isDirectory(dir) ? "+" : "-");
        }
        return sb.toString();
    }

    /** {@code category} changed on disk; recordings and proximity share dirs, so they move together. */
    private void bumpPool(String category) {
        if (category == null || "recordings".equals(category) || "proximity".equals(category)) {
            if (category == null) {
                for (java.util.concurrent.atomic.AtomicLong seq : poolChangeSeq.values()) seq.incrementAndGet();
                return;
            }
            poolChangeSeq.get("recordings").incrementAndGet();
            poolChangeSeq.get("proximity").incrementAndGet();
            return;
        }
        java.util.concurrent.atomic.AtomicLong seq = poolChangeSeq.get(category);
        if (seq != null) seq.incrementAndGet();
    }

    /** A file named {@code fileName} changed: bump every pool whose name gate counts it (null = all). */
    private void bumpPoolsForName(String fileName) {
        if (fileName == null) {
            bumpPool(null);
            return;
        }
        for (String pool : MEASURED_POOLS) {
            if (nameMatchesCategoryPrefix(fileName, namePrefixForCategory(pool),
                    auxiliaryPrefixesForCategory(pool))) {
                poolChangeSeq.get(pool).incrementAndGet();
            }
        }
    }

    private long measureScopedSize(String category) {
        if (isFallbackActiveForCategory(category)) {
            return getDirectoriesTotalSize(category,
                internalScopedDirs(getReapableDirs(category)), namePrefixForCategory(category));
        }
        // Trips keeps its DB-backed aggregate outside internal fallback.
        if ("trips".equals(category)) return getTripsSize();
        return getDirectoriesTotalSize(category, getReapableDirs(category),
                namePrefixForCategory(category));
    }

    /** The byte limit to enforce for a category right now — the effective (configured
     *  clamped to internal capacity) limit during a fallback, else the raw configured
     *  limit. Matches the limit {@link #ensureSpace} actually applies. */
    private long scopedLimitBytesForCategory(String category) {
        long configuredMb = configuredLimitMbForCategory(category);
        if (configuredMb == 0) return 0;
        if (isFallbackActiveForCategory(category)) {
            return effectiveReapLimitBytes(StorageType.INTERNAL, configuredMb);
        }
        // Active EXTERNAL (SD/USB), no fallback: mirror ensureSpace's active-external
        // clamp so the periodic 90% gate / HARD escape / deferred-drain measure against
        // the SAME card-capacity-bounded limit the reaper enforces. Without this the
        // gate would compare the real card pool against an oversized persisted limit,
        // never trip, and the reaper would never be invoked even though it would now
        // reap correctly once called.
        StorageType activeType = activeTypeForCategory(category);
        if (activeType != StorageType.INTERNAL) {
            return activeExternalReapLimitBytes(activeType, configuredMb);
        }
        // Natively-INTERNAL (active == configured == INTERNAL): mirror ensureSpace's
        // internal-capacity clamp (see the `else if (activeType == INTERNAL)` branch)
        // so the gate trips at the SAME bound the reaper enforces. A limit persisted
        // while internal's StatFs transiently read 0 can be up to the 100 GB sentinel;
        // returning that raw value here means the 90% gate / HARD escape / onSaved
        // checks compare the real internal pool against ~100 GB, never trip, and the
        // reaper is never invoked even though it would now clamp+converge once called —
        // internal fills to physical-full with the configured limit silently un-enforced.
        return Math.min(configuredMb * 1024L * 1024L,
            effectiveReapLimitBytes(StorageType.INTERNAL, configuredMb));
    }

    /** The INTERNAL active dir for a category — the dir writes land on during a
     *  fallback. Used as the {@code activeDir} when the reaper is scoped to internal
     *  so its mkdir / log references the volume actually being written. */
    private File internalDirForCategory(String category) {
        switch (category) {
            case "recordings":   return internalRecordingsDir;
            case "surveillance": return internalSurveillanceDir;
            case "proximity":    return internalProximityDir;
            case "trips":        return internalTripsDir;
            default:             return internalRecordingsDir;
        }
    }

    /**
     * Filter a reapable-dir list down to the INTERNAL volume. Used by the
     * active-volume scoping in {@link #ensureSpace} during a fallback so the reaper
     * bounds ONLY internal and NEVER auto-deletes the configured external volume's
     * archive while it's merely full/absent.
     *
     * <p>ALLOWLIST by {@link #INTERNAL_BASE_DIR}'s volume root (/storage/emulated/0)
     * rather than denylisting {@code sdCardPath}/{@code usbPath}: those external-path
     * volatiles can momentarily read null/stale during a card pull/swap (they're
     * assigned in a separate call from the {@code sdCardRecordingsDir} fields this
     * filters), and a null external path would let an external dir slip through a
     * denylist and into the reap set — risking deletion of the external archive.
     * Keeping ONLY internal-volume dirs is immune to that race. Legacy/flat-base
     * paths all live under /storage/emulated/0, so they correctly stay in the set.
     */
    private List<File> internalScopedDirs(List<File> all) {
        final String internalVolumeRoot = "/storage/emulated/0";
        List<File> out = new ArrayList<>(all.size());
        for (File d : all) {
            if (d == null) continue;
            if (d.getAbsolutePath().startsWith(internalVolumeRoot)) out.add(d);
        }
        return out;
    }

    // ==================== Combined-Limit Budget (overcommit advisory) ====================
    //
    // Every category's slider tops out at the FULL volume (the per-category /N share
    // was removed 2026-06 — see the note where PER_CATEGORY_SHARE used to live), and
    // each category picks its volume independently. So Σ(limits landing on one volume)
    // can exceed that volume's capacity, and nothing told the user. Runtime stays safe
    // (each category reaps to its own cap; runPhysicalFreeSpaceEmergencyReap cross-evicts
    // below PHYSICAL_FREE_EMERGENCY_FLOOR_BYTES) but the configured retention silently
    // stops being honoured — surfacing as "recordings on internal even though SD is
    // configured" + "cleanup never frees space". This computes the advisory so the UI
    // can warn BEFORE that happens. Advisory only: never clamps, never blocks a save.
    //
    // Grouped by the CONFIGURED volume, not the active one: the warning is about the
    // user's configuration, and a transient unmount shouldn't retarget the message at
    // internal (that would make the banner flap with the card).
    /**
     * How stale a trips size may be when it's only feeding the overcommit ADVISORY.
     * Comfortably above the ~10s UI poll so the lock-free read in {@link #peekTripsBytes}
     * actually hits — a 5s window (the reaper's own TTL) expired before every poll and
     * put a DB round-trip plus {@code StorageManager.this} on the HTTP path each time.
     * Enforcement never reads through this; only the banner does.
     */
    private static final long ADVISORY_TRIPS_SIZE_MAX_AGE_MS = 30_000;

    /**
     * Categories that consume a per-category MB budget on a volume. Proximity is
     * absent on purpose: its bytes are accounted inside the recordings pool, so
     * listing it here would bill the same cap twice in the overcommit advisory.
     */
    private static final String[] BUDGETED_CATEGORIES =
        { "recordings", "surveillance", "trips" };

    /**
     * Categories with no storage-type picker of their own that follow another
     * category's volume: {@code {follower, leader}} pairs. Proximity has no separate cap
     * and rides recordings' ACC-ON volume, so
     * repointing recordings silently moves proximity's budget too. Published in the
     * advisory payload so the UI can account for the coupling instead of hardcoding
     * a policy that lives here.
     */
    private static final String[][] CATEGORY_FOLLOWS = { { "proximity", "recordings" } };

    /**
     * Combined-limit budget for one volume: how much retention the user has
     * configured to land there versus what the volume can actually hold.
     *
     * <p>Two ceilings, because they answer different questions:
     * <ul>
     *   <li>{@code usableMb} — the volume's full capacity minus
     *       {@link #VOLUME_HEADROOM_MB}. Exceeding it means the configuration is
     *       impossible on ANY empty card of this size.
     *   <li>{@code reachableMb} — usable minus whatever foreign data already sits on
     *       the volume (BYD's own CDR dashcam files, other apps, user media). Exceeding
     *       this means the configuration is impossible on THIS card as it is right now,
     *       which is the case users actually hit. Derived from free space rather than a
     *       directory walk so it costs two StatFs reads, not a FUSE tree scan.
     * </ul>
     *
     * <p>{@code ourUsedMb} comes from the TTL-cached WHOLE-POOL category sizes, which
     * span every volume a category has files on (the inactive mirror + legacy paths).
     * For a category with a stale cross-volume mirror that slightly overstates what
     * sits on this volume, so {@code reachableMb} reads slightly high and the advisory
     * under-warns. That is the correct direction to be wrong in for a non-blocking
     * hint — a false "you're fine" costs a late reap, a false alarm costs trust — and
     * it keeps this off the uncached-walk path the reaper owns.
     */
    public static class VolumeBudget {
        public StorageType type;
        /** Σ configured limits (MB) of categories assigned to this volume. */
        public long configuredMb;
        /** Σ configured limits (MB) of only those categories whose CURRENT byte usage
         *  is known (see {@link #measureVolumeUsage}). Equals {@code configuredMb}
         *  once every category on the volume has a measured size. {@code overReachable}
         *  compares THIS against {@code reachableMb} so both sides of that inequality
         *  cover the same category set; {@code overCapacity} uses the full sum. */
        public long measuredConfiguredMb;
        /** Volume total − VOLUME_HEADROOM_MB, in MB. 0 when unreadable/unmounted. */
        public long usableMb;
        /** usableMb − foreign bytes already on the volume. Floored at 0. */
        public long reachableMb;
        /** Live free space (MB). 0 when unreadable/unmounted. */
        public long freeMb;
        /** Bytes our own categories currently occupy on this volume, in MB. */
        public long ourUsedMb;
        /** True when the volume is mounted and StatFs returned a positive total. */
        public boolean measurable;
        /** True when the volume's SIZE is known and its ceiling is a real derived value —
         *  the only fact {@code overCapacity} needs. Distinct from {@code measurable},
         *  which additionally requires a trustworthy free-space reading: a 100%-full card
         *  reports 0 free, and gating the size-based claim on that silenced it for exactly
         *  the user investigating why cleanup never frees space. */
        public boolean capacityKnown;
        /** configuredMb > usableMb — impossible on a card of this size, empty or not. */
        public boolean overCapacity;
        /** configuredMb > reachableMb — impossible given what's already on this card. */
        public boolean overReachable;
        /** Category keys contributing to configuredMb, in BUDGETED_CATEGORIES order. */
        public final List<String> categories = new ArrayList<>();
        /** The subset of {@link #categories} whose current byte usage is KNOWN, i.e. the
         *  ones summed into {@link #measuredConfiguredMb} and {@link #ourUsedMb}.
         *  Published explicitly because a client cannot infer it: measurability depends
         *  on cache presence, not on anything else in this payload. A client adjusting
         *  the sums for an unsaved slider must only move the measured sum when its own
         *  category is in here, or it compares a demand figure against a supply figure
         *  that never included that category's bytes. */
        public final List<String> measuredCategories = new ArrayList<>();
        /** Per-category configured limit (MB), parallel to {@link #categories}. Lets a
         *  client recompute the sum with an unsaved slider value substituted for its own
         *  category — without it, live feedback would have to guess the stored value it
         *  is replacing (the page's own field is already mutated by the slider handler). */
        public final List<Long> categoryLimitsMb = new ArrayList<>();
    }

    /**
     * Compute the {@link VolumeBudget} for EVERY volume, including ones no category
     * currently targets (those carry {@code configuredMb == 0} and an empty
     * {@code categories} list). Untargeted volumes are included so the UI can evaluate
     * a PENDING storage-type switch against the destination's real capacity before the
     * user commits it; a client picking the entry for its own category must therefore
     * skip empty ones rather than assume every entry has contributors.
     *
     * <p>Cost: two StatFs reads per targeted volume plus the TTL-cached category sizes
     * (never an uncached walk) — safe to call on the /api/settings/storage poll path.
     * Reads the limit fields under {@code configChangeLock} so the sum can't mix a
     * pre-update and post-update value while a peer setter or
     * {@link #reclampLimitsToMountedCeilings} is mid-write.
     */
    public List<VolumeBudget> computeVolumeBudgets() {
        // Snapshot limits + types atomically; all StatFs/size work happens after the
        // lock is dropped so we never hold the config monitor across volume I/O.
        long[] limits = new long[BUDGETED_CATEGORIES.length];
        StorageType[] types = new StorageType[BUDGETED_CATEGORIES.length];
        synchronized (configChangeLock) {
            for (int i = 0; i < BUDGETED_CATEGORIES.length; i++) {
                limits[i] = configuredLimitMbForCategory(BUDGETED_CATEGORIES[i]);
                types[i]  = configuredTypeForCategory(BUDGETED_CATEGORIES[i]);
            }
        }

        List<VolumeBudget> out = new ArrayList<>(3);
        for (StorageType type : StorageType.values()) {
            // Emit an entry for EVERY volume, including ones no category currently
            // targets (configuredMb 0). Omitting the untargeted ones starved the UI of
            // capacity data for exactly the riskiest action: repointing a 100 GB limit
            // onto a fresh ~8 GB internal volume produced no entry, so the client had
            // nothing to compare against and stayed silent until one poll AFTER Apply.
            VolumeBudget b = new VolumeBudget();
            b.type = type;
            for (int i = 0; i < BUDGETED_CATEGORIES.length; i++) {
                if (types[i] != type) continue;
                b.configuredMb += limits[i];
                b.categories.add(BUDGETED_CATEGORIES[i]);
                b.categoryLimitsMb.add(limits[i]);
            }

            // Availability FIRST, then the StatFs pair — mirrors getEffectiveMaxLimitMb's
            // `sdCardAvailable ? getSdCardTotalSpace() : 0` gate. Probing an absent volume
            // first widened the window in which total and free come from different mount
            // epochs: a card pulled between them yields total>0 with free==0, and a 0 free
            // drives reachableMb to 0 → a FALSE "impossible on this card" banner. A false
            // alarm is the one direction this advisory must not err in.
            boolean mounted = (type == StorageType.INTERNAL)
                || (type == StorageType.SD_CARD ? sdCardAvailable : usbAvailable);
            long totalBytes = mounted ? liveVolumeTotalBytes(type) : 0;
            long freeBytes  = mounted ? volumeFreeBytes(type) : 0;
            // TWO independent knowledge gates, because the two claims need different
            // facts. overCapacity ("Σ limits exceed this card's size") is a pure
            // configuration statement that needs ONLY the total; gating it on free space
            // silenced it on a genuinely 100%-full FAT/exFAT card, where
            // getAvailableBytes() legitimately returns 0 — exactly the user who is
            // investigating why cleanup never frees space. overReachable additionally
            // needs a trustworthy free reading: a 0 free on a positive total is either a
            // full volume or a mid-pull tear between the two probes, and those are
            // indistinguishable here, so that claim stays suppressed and the next poll
            // (10s) decides.
            //
            // volumeCeilingMb floors at MIN_LIMIT_MB, so usableMb is FABRICATED until the
            // volume exceeds headroom + that floor (a 300MB volume reports 100 usable when
            // the truth is 44). Mirror the floor exactly; a fabricated ceiling can't
            // support the over-capacity claim in either direction.
            boolean ceilingIsReal =
                ((totalBytes / 1024L / 1024L) - VOLUME_HEADROOM_MB) > MIN_LIMIT_MB;
            b.capacityKnown = mounted && totalBytes > 0 && ceilingIsReal;
            b.measurable    = mounted && totalBytes > 0 && freeBytes > 0;

            if (mounted && totalBytes > 0) {
                b.usableMb = volumeCeilingMb(totalBytes);
                // overCapacity uses the FULL configured sum: it compares configuration
                // against physical size and needs no usage measurement, so it stays exact
                // for every category including the unmeasurable ones.
                b.overCapacity = b.capacityKnown && b.configuredMb > b.usableMb;
            }
            if (b.measurable) {
                b.freeMb = freeBytes / 1024L / 1024L;
                // ONE measurability snapshot drives both sides — see measureVolumeUsage.
                long[] usage =
                    measureVolumeUsage(b.categories, b.categoryLimitsMb, b.measuredCategories);
                b.ourUsedMb = usage[0] / 1024L / 1024L;
                b.measuredConfiguredMb = usage[1];
                // Reachable = what we could grow into: current free space plus what we
                // already occupy (our own files are reclaimable by our own reaper), minus
                // the ENOSPC headroom we must never consume. Foreign data is excluded by
                // construction — it is neither free nor ours.
                long reachable = b.freeMb + b.ourUsedMb - VOLUME_HEADROOM_MB;
                b.reachableMb = Math.max(0, Math.min(reachable, b.usableMb));
                b.overReachable = b.measuredConfiguredMb > b.reachableMb;
            }
            out.add(b);
        }
        return out;
    }

    /** Live free bytes for a volume; 0 when unreadable. Mirrors {@link #liveVolumeTotalBytes}. */
    private long volumeFreeBytes(StorageType type) {
        switch (type) {
            case SD_CARD: return getSdCardFreeSpace();
            case USB:     return getUsbFreeSpace();
            case INTERNAL:
            default:      return getInternalFreeSpace();
        }
    }

    /**
     * Fill both sides of the reachable comparison from ONE measurability snapshot.
     *
     * <p>MUST NOT trigger a directory walk. This runs on the HTTP thread serving
     * /api/settings/storage, which the web UI polls every ~10s, and the public size
     * getters can BLOCK:
     * <ul>
     *   <li>{@link #categoryStatCached}'s cold branch (no value yet for a category)
     *       walks INLINE under a per-category gate. Nothing else in the codebase reads
     *       {@code categorySizeCached("proximity")} and the boot primer only warms
     *       recordings + surveillance, so proximity's entry is permanently cold —
     *       every poll would have paid a full walk of every proximity dir. {@code
     *       getDirectoriesTotalSize} uses bare {@code listFiles()} with no deadline,
     *       and a flaky FUSE mount blocks inside native readdir indefinitely, so one
     *       wedged walk would park every later poll on the gate and drain the HTTP pool.
     *   <li>{@link #getTripsSize}'s fallback ({@code getTripsSizeWithCache}) is
     *       {@code synchronized(this)} and walks while holding that monitor —
     *       the same monitor {@link #saveConfig()} needs, which the storage-type
     *       setters call from inside {@code mountLock → configChangeLock}. A
     *       10-20 minute full-storage walk there convoys the mount path.
     * </ul>
     * So this reads only figures already available cheaply ({@link #peekCategoryBytes}),
     * and a category whose bytes are UNKNOWN is dropped from BOTH sides — substituting 0
     * for its bytes while still counting its limit produced a permanent false alarm. The
     * reaper's uncached path ({@link #scopedSizeForCategory}) is deliberately untouched.
     *
     * <p>Reading the predicate twice (once for the bytes, once for the limits) let a
     * concurrent cold walk publish a category's entry BETWEEN the two passes: the
     * supply side would then exclude that category's bytes while the demand side
     * included its limit, guaranteeing a spurious warning for that poll. Entries only
     * ever go absent→present (nothing removes from the cache; markStale only backdates
     * the timestamp), so the race is strictly one-way over-warn — but a single pass
     * removes it for free.
     *
     * @return {@code {ourBytes, measuredConfiguredMb}}, and appends the measured
     *         category keys to {@code outMeasured}.
     */
    private long[] measureVolumeUsage(List<String> categories, List<Long> limitsMb,
                                      List<String> outMeasured) {
        long ourBytes = 0;
        long demandMb = 0;
        for (int i = 0; i < categories.size(); i++) {
            String category = categories.get(i);
            long bytes = peekCategoryBytes(category);
            if (bytes < 0) continue;                      // unmeasurable → drop from BOTH
            ourBytes += bytes;
            if (i < limitsMb.size() && limitsMb.get(i) != null) demandMb += limitsMb.get(i);
            if (outMeasured != null) outMeasured.add(category);
        }
        return new long[] { ourBytes, demandMb };
    }

    /**
     * Non-blocking current byte usage for {@code category}, or {@code -1} when it can't
     * be known cheaply. THE single measurability predicate — both the supply side
     * (the bytes) and the demand side (the limits) — both computed by
     * {@link #measureVolumeUsage} — must ask this same question, or they compare
     * different category sets.
     *
     * <p>{@code trips} does not live in the category stat cache (its size is DB-backed),
     * so a cache-only peek reported it unmeasurable forever — and a volume hosting ONLY
     * trips then had {@code measuredConfiguredMb == 0}, which silently disabled the
     * free-space warning entirely for that volume. Use the DB aggregate instead, but
     * ONLY on the path that is genuinely cheap: {@code getTripsSizeFromDbCached} is an
     * indexed SUM behind a 5s TTL. It is gated on {@code isBackfillComplete()} so we
     * never fall through to {@code getTripsSizeWithCache}, whose FUSE walk under
     * {@code synchronized(this)} is exactly what must stay off this poll path.
     */
    private long peekCategoryBytes(String category) {
        if ("trips".equals(category)) return peekTripsBytes();
        return peekCachedCategorySize(category);
    }

    /**
     * Trips bytes without blocking, or {@code -1} when not cheaply knowable.
     *
     * <p>Prefers the already-populated 5s TTL value, read WITHOUT taking
     * {@code StorageManager.this}. That matters because this runs on the ~10s
     * /api/settings/storage poll (up to three pages open) and {@code this} is the same
     * monitor {@link #saveConfig()} needs — and saveConfig is called from inside
     * {@code mountLock → configChangeLock} by the storage-type setters, so every
     * acquisition here is a chance to convoy the mount path behind a DB round-trip.
     * A warm read costs nothing and skips both that monitor and the
     * {@code isBackfillComplete()} query.
     *
     * <p>On a cold/expired entry it does take the slower path once. That path can never
     * reach {@code getTripsSizeWithCache}'s FUSE walk for a STRUCTURAL reason — this
     * method never calls {@code getTripsSize()}, which is the walk's only caller — and
     * NOT because of any {@code isBackfillComplete()} gate (see the body: that gate was
     * deliberately removed because a restored backup pins it false forever).
     * Ordering is one-way ({@code StorageManager.this → TripDatabase.this});
     * TripDatabase only calls back into StorageManager from its recovery path, which is
     * guarded by an AtomicBoolean rather than its monitor, so there is no cycle.
     */
    private long peekTripsBytes() {
        // Fast path: recent-enough value, no monitors, no queries. Read the TIMESTAMP
        // first, then the size — the writer publishes size before timestamp, so this
        // order can only pair a timestamp with a size at least as new as it, i.e. the
        // staleness check is conservative. (Reading size first could pair a pre-write
        // size with the post-write timestamp and serve a stale figure as fresh.)
        //
        // ADVISORY_TRIPS_SIZE_MAX_AGE_MS, not the reaper's 5s TTL: at a ~10s poll a 5s
        // window ALWAYS expires, so the fast path never fired and every poll paid
        // StorageManager.this + two DB round-trips — on the same monitor saveConfig()
        // needs from inside mountLock→configChangeLock. A banner tolerates a
        // half-minute-old size; the reaper's own TTL is untouched.
        // `> 0`, not `>= 0`: a cached 0 is the ambiguous failure/empty value discussed
        // below and must not short-circuit as a measured figure.
        long now = System.currentTimeMillis();
        long stamp = cachedTripsDbSizeAt;
        long cached = cachedTripsDbSize;
        if (cached > 0 && (now - stamp) < ADVISORY_TRIPS_SIZE_MAX_AGE_MS) {
            return cached;
        }
        // Negative-result coalescing. Without this, a cached 0 — an empty trips store, or a
        // persistently failing DB — fails the `> 0` test on EVERY poll and falls through to
        // the synchronized slow path, re-acquiring StorageManager.this (the monitor
        // saveConfig() needs from inside mountLock→configChangeLock) 6x/min per open page.
        // That is exactly the convoy the fast path exists to prevent, reinstated in the one
        // state where it's stickiest. Remember WHEN we last tried, not just what we got, so
        // an unmeasurable answer coalesces on the same window as a measurable one.
        if ((now - advisoryTripsUnknownAt) < ADVISORY_TRIPS_SIZE_MAX_AGE_MS) {
            return -1L;
        }
        try {
            com.overdrive.app.trips.TripAnalyticsManager tam =
                    com.overdrive.app.daemon.CameraDaemon.getTripAnalyticsManager();
            if (tam != null) {
                com.overdrive.app.trips.TripDatabase db = tam.getDatabase();
                if (db != null) {
                    // A 0 from the DB is AMBIGUOUS — getTotalSizeBytes() returns 0 both
                    // for "no trips" and for any failure (bad connection, query error).
                    // Reporting a failure as "measured 0 bytes" shrinks reachableMb and
                    // pushes toward a FALSE ALARM, the one direction this advisory must
                    // not err in. Treat 0 as unmeasurable instead: trips drops out of both
                    // sides, which merely under-states demand. The cost is that a genuinely
                    // empty trips store is also treated as unknown — harmless, since 0
                    // bytes contributes nothing to either side anyway.
                    // Deliberately NOT gated on isBackfillComplete(). That flag means
                    // "every row has a stat'ed size", which a RESTORED BACKUP makes
                    // permanently false: import inserts rows with size_bytes = 0, the
                    // backfill skips any row whose stat yields 0 (imported rows have no
                    // telemetry file to stat), and the orphan sweep deliberately spares
                    // imported rows so a restore isn't wiped. Gating on it meant one
                    // restore silently disabled the trips free-space warning for the life
                    // of the install — the exact defect this measurability path exists to
                    // fix. The SUM is an approximation in that state (imported rows
                    // contribute 0), which under-states demand: the accepted direction.
                    long bytes = getTripsSizeFromDbCached(db);
                    if (bytes > 0) return bytes;
                }
            }
        } catch (Throwable ignored) {
            // No daemon / no DB in this process — unmeasurable, same as a cold cache.
        }
        // Stamp the unmeasurable answer so the next ADVISORY_TRIPS_SIZE_MAX_AGE_MS of
        // polls short-circuit above instead of re-taking the monitor. `now` predates the
        // DB work, so the window is measured conservatively from the attempt's start.
        advisoryTripsUnknownAt = now;
        return -1L;   // NEVER the walking fallback from here
    }

    /** When peekTripsBytes last concluded "trips size unknown". Coalesces the negative
     *  result on the same window as a positive one; see peekTripsBytes. volatile for the
     *  same lock-free-read reason as the size/timestamp pair. */
    private volatile long advisoryTripsUnknownAt = 0;

    /**
     * Last known cached size (bytes) for {@code category}, or {@code -1} when there is
     * no entry — callers MUST distinguish "measured 0 bytes" from "never measured".
     * Never walks, never spawns a refresh, never blocks on anything but the short
     * {@code categoryStatCacheLock} critical section — deliberately NOT a
     * {@link #categorySizeCached} call, whose cold branch walks inline.
     *
     * <p>Stale entries are returned as-is: the regular getters elsewhere on this
     * response already kick the stale-while-revalidate refresh for the categories they
     * read. Invalidation backdates the timestamp without discarding the size.
     */
    private long peekCachedCategorySize(String category) {
        synchronized (categoryStatCacheLock) {
            CategoryStats stats = cachedCategoryStats.get(category);
            return (stats != null && stats.sizeBytes >= 0) ? stats.sizeBytes : -1L;
        }
    }

    /** Human label for a storage type, used in budget log lines. */
    private static String volumeLabel(StorageType type) {
        switch (type) {
            case SD_CARD: return "SD card";
            case USB:     return "USB";
            case INTERNAL:
            default:      return "Internal";
        }
    }

    /**
     * The combined-limit advisory as a JSON array, one object per targeted volume.
     * Emitted verbatim by /api/settings/storage AND /api/trips/storage so both
     * settings pages render the same warning from one computation — a per-page
     * re-derivation would drift the moment one page learns about a new category.
     *
     * <p>Never throws: on any failure it returns an empty array so a broken advisory
     * degrades to "no warning" instead of failing the settings response that carries
     * the sliders. Entries are emitted for every volume regardless of overcommit —
     * the {@code overCapacity}/{@code overReachable} flags, not the array's presence,
     * are what a client renders on.
     */
    public org.json.JSONArray getStorageBudgetJson() {
        org.json.JSONArray arr = new org.json.JSONArray();
        try {
            // Volume-coupling map, repeated on each entry so a client that reads a
            // single entry still sees it. Small and fixed-size.
            org.json.JSONArray follows = new org.json.JSONArray();
            for (String[] pair : CATEGORY_FOLLOWS) {
                follows.put(new JSONObject().put("category", pair[0]).put("followsVolumeOf", pair[1]));
            }
            for (VolumeBudget b : computeVolumeBudgets()) {
                JSONObject o = new JSONObject();
                o.put("storageType", b.type.name());
                o.put("label", volumeLabel(b.type));
                o.put("configuredMb", b.configuredMb);
                o.put("measuredConfiguredMb", b.measuredConfiguredMb);
                o.put("usableMb", b.usableMb);
                o.put("reachableMb", b.reachableMb);
                o.put("freeMb", b.freeMb);
                o.put("ourUsedMb", b.ourUsedMb);
                o.put("measurable", b.measurable);
                o.put("capacityKnown", b.capacityKnown);
                o.put("overCapacity", b.overCapacity);
                o.put("overReachable", b.overReachable);
                o.put("categories", new org.json.JSONArray(b.categories));
                o.put("measuredCategories", new org.json.JSONArray(b.measuredCategories));
                o.put("categoryLimitsMb", new org.json.JSONArray(b.categoryLimitsMb));
                o.put("categoryFollows", follows);
                arr.put(o);
            }
        } catch (Throwable t) {
            logWarn("Could not build storage budget advisory: " + t.getMessage());
            return new org.json.JSONArray();
        }
        return arr;
    }
    
    // ==================== Storage Stats ====================
    
    // Reporting only: enforcement uses measureScopedSize, not this cache.
    // TTL exceeds the 10s UI poll; invalidation marks entries stale on save/reap.
    // One scan publishes both figures. Never hold the cache lock across FUSE I/O
    // or use the StorageManager monitor (also held during config/trip operations).
    private static final long CATEGORY_STAT_CACHE_MS = 15_000;
    private final Object categoryStatCacheLock = new Object();

    private static final class CategoryStats {
        final long sizeBytes;
        final int count;
        // Read/written only under categoryStatCacheLock after publication.
        long atMs;

        CategoryStats(long sizeBytes, int count) {
            this.sizeBytes = sizeBytes;
            this.count = count;
        }
    }

    private final java.util.Map<String, CategoryStats> cachedCategoryStats = new java.util.HashMap<>();

    private long categorySizeCached(String category) {
        return categoryStatCached(category).sizeBytes;
    }

    private int categoryCountCached(String category) {
        return categoryStatCached(category).count;
    }

    // ---------------- STALE-WHILE-REVALIDATE ----------------
    //
    // In-flight guard for the async refresh, so N concurrent readers (both
    // categories × size+count, plus several HTTP clients) collapse onto ONE
    // background walk per category instead of stacking threads on a FUSE mount.
    private final java.util.Set<String> refreshInFlight = new java.util.HashSet<>();

    /**
     * Fresh entries return immediately; stale entries return their previous value
     * and schedule one background refresh per category. Cold reads walk inline
     * under a per-category gate rather than invent a zero usage figure.
     */
    private CategoryStats categoryStatCached(String category) {
        // Monotonic age: RTC corrections must not extend the TTL.
        long now = statClockMs();
        synchronized (categoryStatCacheLock) {
            CategoryStats e = cachedCategoryStats.get(category);
            if (e != null) {
                if ((now - e.atMs) < CATEGORY_STAT_CACHE_MS) {
                    return e;
                }
                // Stale: serve it now, refresh behind the response. add() returns
                // false when a refresh for this category is already running, which
                // is what collapses a burst of readers onto a single walk.
                if (refreshInFlight.add(category)) {
                    // Roll the in-flight marker back if the thread never starts.
                    // t.start() can throw OutOfMemoryError (pthread_create under
                    // thread exhaustion — this daemon spawns ad-hoc threads
                    // freely), and the compensating remove() lives in the thread
                    // body, so without this the category would stay "in flight"
                    // forever and NEVER refresh again: markStale only backdates
                    // the entry, so the cold path can't rescue it either and the
                    // figure freezes for the daemon's lifetime.
                    boolean started = false;
                    try {
                        kickCategoryStatRefresh(category);
                        started = true;
                    } catch (Throwable t) {
                        logWarn("Category stat refresh spawn failed for " + category
                                + ": " + t);
                    } finally {
                        if (!started) refreshInFlight.remove(category);
                    }
                }
                return e;
            }
        }
        // Cold: no prior value for this category — must walk inline rather than
        // fabricate a 0. Serialised on a per-category monitor so the ~4 readers
        // of a single /api/settings/storage response (and any concurrent client)
        // perform ONE walk and the rest wait for it, instead of each launching
        // its own walk over the same FUSE dirs. Deliberately NOT
        // categoryStatCacheLock — that must never be held across a walk.
        Object gate;
        synchronized (coldWalkGates) {
            gate = coldWalkGates.computeIfAbsent(category, k -> new Object());
        }
        synchronized (gate) {
            // Re-check: a walk that completed while we waited on the gate has
            // already published, so use it instead of walking again.
            synchronized (categoryStatCacheLock) {
                CategoryStats e = cachedCategoryStats.get(category);
                if (e != null) return e;
            }
            return refreshCategoryStats(category);
        }
    }

    /** Per-category monitors serialising the cold (no-value-yet) inline walk. */
    private final java.util.Map<String, Object> coldWalkGates = new java.util.HashMap<>();

    /** Monotonic millisecond clock for the stat-cache TTL. Falls back to
     *  System.nanoTime (also monotonic) if the Android class isn't present, so
     *  this never depends on wall-clock corrections. */
    private static long statClockMs() {
        try {
            return android.os.SystemClock.elapsedRealtime();
        } catch (Throwable t) {
            return System.nanoTime() / 1_000_000L;
        }
    }

    /** Caller holds the cache lock and has added category to refreshInFlight. */
    private void kickCategoryStatRefresh(String category) {
        // Below the request/encoder threads: this is a reporting refresh and must
        // never compete with clip writing for I/O.
        Thread t = com.overdrive.app.daemon.DaemonThreads.thread("CategoryStatRefresh-" + category, com.overdrive.app.daemon.DaemonThreads.Work.HOUSEKEEPING, () -> {
            try {
                refreshCategoryStats(category);
            } catch (Throwable thr) {
                logWarn("Async category stat refresh failed for " + category
                        + ": " + thr.getMessage());
            } finally {
                synchronized (categoryStatCacheLock) {
                    refreshInFlight.remove(category);
                }
            }
        });
        t.start();
    }

    /** Scan outside the cache lock; publish both values with one freshness stamp. */
    private CategoryStats refreshCategoryStats(String category) {
        final long seqAtStart;
        synchronized (categoryStatCacheLock) {
            seqAtStart = statInvalidationSeq;
        }
        CategoryStats stats = scanCategoryStats(category, getReapableDirs(category),
                namePrefixForCategory(category));
        long at = statClockMs();
        synchronized (categoryStatCacheLock) {
            // Invalidation during the scan must not make the old result look fresh.
            stats.atMs = statInvalidationSeq != seqAtStart ? 0L : at;
            cachedCategoryStats.put(category, stats);
        }
        return stats;
    }

    /**
     * Mark a category (or all categories) stale after a save/reap. Keep the last
     * values so the next reporting read refreshes asynchronously, not on the HTTP
     * thread. The generation also marks an in-flight scan stale on publication.
     * No filesystem I/O is done while holding this lock.
     */
    public void invalidateCategorySizeCache(String category) {
        bumpPool(category);
        synchronized (categoryStatCacheLock) {
            statInvalidationSeq++;   // makes any in-flight walk publish as stale
            if (category == null) {
                for (CategoryStats stats : cachedCategoryStats.values()) {
                    stats.atMs = 0L;
                }
            } else {
                CategoryStats stats = cachedCategoryStats.get(category);
                if (stats != null) stats.atMs = 0L;
            }
        }
    }

    /** {@link #invalidateCategorySizeCache} for just the pools that count {@code changed}; null = all. */
    public void invalidateSizeCacheFor(File changed) {
        if (changed == null) {
            invalidateCategorySizeCache(null);
            return;
        }
        String name = changed.getName();
        boolean matched = false;
        for (String pool : MEASURED_POOLS) {
            if (nameMatchesCategoryPrefix(name, namePrefixForCategory(pool),
                    auxiliaryPrefixesForCategory(pool))) {
                invalidateCategorySizeCache(pool);
                matched = true;
            }
        }
        if (!matched) invalidateCategorySizeCache(null);
    }

    /** Bumped by every invalidation; sampled by {@link #refreshCategoryStats}
     *  before it walks so a mutation landing mid-walk isn't clobbered by the
     *  walk's own publish. Guarded by {@link #categoryStatCacheLock}. */
    private long statInvalidationSeq = 0L;

    /**
     * Get current size of recordings across all locations (active dir, the
     * inactive internal/SD-card mirror, and legacy app-files paths).
     *
     * Must match the dirs the cleanup actually reaps — otherwise the UI can
     * report 800 MB used while the limit is 500 MB and cleanup never fires.
     *
     * <p>Reporting path: {@value #CATEGORY_STAT_CACHE_MS}ms TTL-cached. The
     * reaper uses {@link #measureScopedSize(String)}.
     */
    public long getRecordingsSize() {
        return categorySizeCached("recordings");
    }

    /**
     * Get current size of surveillance across all locations (active dir, the
     * inactive internal/SD-card mirror, and the legacy sentry_events path).
     */
    public long getSurveillanceSize() {
        return categorySizeCached("surveillance");
    }

    /**
     * Get recordings file count across all locations (active + inactive
     * mirror + legacy). Matches the size accounting so per-file averages
     * line up with reported totals.
     */
    public int getRecordingsCount() {
        return categoryCountCached("recordings");
    }

    /**
     * Get surveillance events file count across all locations.
     */
    public int getSurveillanceCount() {
        return categoryCountCached("surveillance");
    }

    /**
     * Get current size of trips directory in bytes.
     *
     * <p>Prefers the DB-backed aggregate ({@code size_bytes + sidecar_size_bytes}
     * column sum) once the one-shot backfill has populated every legacy row.
     * On full-storage / FUSE-mounted SD cards the legacy filesystem walk took
     * 10-20 minutes — the storage card on trips.html would block until that
     * completed. The DB query is sub-millisecond.
     *
     * <p>While backfill is still running (or if the trip analytics manager
     * isn't initialised yet), falls back to the legacy walk wrapped in a 30s
     * in-memory cache so concurrent storage-card requests during the
     * backfill window don't pile up. Once {@code isBackfillComplete()} flips
     * to true, the DB path takes over and the cache path is unreachable.
     */
    public long getTripsSize() {
        try {
            com.overdrive.app.trips.TripAnalyticsManager tam =
                    com.overdrive.app.daemon.CameraDaemon.getTripAnalyticsManager();
            if (tam != null) {
                com.overdrive.app.trips.TripDatabase db = tam.getDatabase();
                if (db != null && db.isBackfillComplete()) {
                    return getTripsSizeFromDbCached(db);
                }
            }
        } catch (Throwable t) {
            // Fall through to direct walk
        }
        // Fallback: legacy walk + 30s in-memory cache so concurrent requests
        // during the backfill window don't pile up. Once backfill completes,
        // the DB path takes over and this is unreachable.
        return getTripsSizeWithCache();
    }

    private long cachedTripsSize = -1;
    private long cachedTripsSizeAt = 0;
    private static final long TRIPS_SIZE_CACHE_MS = 30_000;

    // Short TTL cache for the DB-backed SUM(size_bytes+sidecar_size_bytes)
    // aggregate. The query itself is sub-ms but it serializes on
    // TripDatabase's monitor; without this cache, repeated ensureTripsSpace
    // calls under tripsCleanupLock would each pay the round-trip while
    // holding the lock, deferring peer cleanup. 5s is short enough that
    // storage bookkeeping stays accurate but long enough to coalesce bursts.
    // volatile: peekTripsBytes reads these OUTSIDE synchronized(this) to keep the
    // advisory's poll path off that monitor (see its javadoc). Without volatile a write
    // published under the monitor establishes no happens-before for that lock-free read,
    // so it could see a stale size paired with a fresh timestamp (long tearing is also
    // permitted for non-volatile longs on 32-bit VMs). Writers still hold the monitor.
    private volatile long cachedTripsDbSize = -1;
    private volatile long cachedTripsDbSizeAt = 0;
    private static final long TRIPS_DB_SIZE_CACHE_MS = 5_000;

    private synchronized long getTripsSizeFromDbCached(
            com.overdrive.app.trips.TripDatabase db) {
        long now = System.currentTimeMillis();
        if (cachedTripsDbSize >= 0 && (now - cachedTripsDbSizeAt) < TRIPS_DB_SIZE_CACHE_MS) {
            return cachedTripsDbSize;
        }
        long size = db.getTotalSizeBytes();
        cachedTripsDbSize = size;
        cachedTripsDbSizeAt = now;
        return size;
    }

    private synchronized long getTripsSizeWithCache() {
        long now = System.currentTimeMillis();
        if (cachedTripsSize >= 0 && (now - cachedTripsSizeAt) < TRIPS_SIZE_CACHE_MS) {
            return cachedTripsSize;
        }
        long size = getDirectoriesTotalSize("trips", getReapableDirs("trips"), namePrefixForCategory("trips"));
        cachedTripsSize = size;
        cachedTripsSizeAt = now;
        return size;
    }

    /**
     * Result of a directory enumeration that records whether the listing is
     * AUTHORITATIVE (complete) or merely best-effort (partial / failed).
     *
     * <p>{@code complete} is true only when the enumeration provably saw the
     * whole directory: a non-null Java {@code listFiles()} return, or a shell
     * {@code ls} whose stdout drain finished AND whose child exited 0. A
     * timed-out drain (partial list), a non-zero exit, an exception, or a
     * missing/unreadable directory all yield {@code complete == false}.
     *
     * <p>Consumers that DELETE based on absence (RecordingsIndex reconcile
     * Phase 2) must only treat a directory's contents as ground truth when
     * {@code complete} is true — a partial or failed listing looks identical
     * to "files deleted" otherwise, and can authorize destructive pruning of
     * rows whose files are actually still on disk (audit finding: exists() +
     * isDirectory() alone does not prove enumeration succeeded). Additive
     * consumers (upsert paths) can always use {@code files}: acting on a
     * partial list only under-adds, which self-corrects on the next pass.
     */
    public static final class DirListing {
        public final File[] files;
        public final boolean complete;

        DirListing(File[] files, boolean complete) {
            this.files = files != null ? files : new File[0];
            this.complete = complete;
        }
    }

    /**
     * SOTA: List files via shell command when direct access fails.
     * This handles the case where UI app owns the directory but daemon needs to list files.
     * Returns every file in the directory regardless of extension.
     */
    private File[] listFilesViaShell(File dir) {
        return listFilesViaShellChecked(dir).files;
    }

    /**
     * Same as {@link #listFilesViaShell(File)} but reports completeness —
     * see {@link DirListing}. The listing is complete only when the stdout
     * drain finished before the deadline AND the child exited 0.
     */
    private DirListing listFilesViaShellChecked(File dir) {
        return listFilesViaShellChecked(dir, 4_000L);
    }

    private DirListing listFilesViaShellChecked(File dir, long drainTimeoutMs) {
        if (RemovableStorageFs.isRouted(dir)) {
            // Routed volumes are only reachable through the app; its listing is complete or null.
            File[] listed = RemovableStorageFs.listFiles(dir);
            return new DirListing(listed, listed != null);
        }
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"ls", dir.getAbsolutePath()});
            final Process proc = p;
            final java.util.List<File> files =
                java.util.Collections.synchronizedList(new java.util.ArrayList<File>());

            // Run the stdout drain on a daemon thread so we can bound the WHOLE
            // read, not just the post-EOF wait. A bare readLine() loop blocks
            // indefinitely if `ls` hangs mid-write on a bad FUSE-bridged volume
            // (a real fault on these head-units) — the previous waitForBounded
            // here only fired AFTER stdout EOF, so a mid-write stat hang was
            // still unbounded. We give the drain a hard deadline and
            // destroyForcibly() the child on timeout (which unblocks the
            // reader's readLine with EOF). Conservative on timeout: we return
            // whatever lines were drained before the deadline — under-counting
            // self-corrects on the next reap/ticker pass; we never delete a file
            // we didn't fully see.
            Thread drain = new Thread(() -> {
                try (java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(proc.getInputStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.isEmpty()) continue;
                        files.add(new File(dir, line));
                    }
                } catch (Exception ignored) {
                    // Stream closed by destroyForcibly on timeout, or read error
                    // — return whatever we have.
                }
            }, "listFilesViaShell-drain");
            drain.setDaemon(true);
            drain.start();
            drain.join(drainTimeoutMs);
            boolean complete = false;
            if (drain.isAlive()) {
                logWarn("listFilesViaShell(" + dir.getName() + "): `ls` drain exceeded "
                    + (drainTimeoutMs / 1000) + "s"
                    + " — killing child and returning partial list (" + files.size() + " so far)");
                p.destroyForcibly();
                // Give the kernel a moment to close the stream so the drain
                // thread unblocks and stops touching `files` before we snapshot.
                drain.join(500);
                // complete stays false — the list is (potentially) partial.
            } else {
                // Drain finished; reap the (now-exited or about-to-exit) child.
                // The listing is authoritative only on a clean 0 exit — a
                // non-zero `ls` (EIO on a dying FUSE mount, permission fault)
                // can have emitted a prefix of the directory before failing,
                // which is indistinguishable from a complete listing without
                // the exit code.
                int exit = waitForBounded(p, 1_000, "listFilesViaShell(" + dir.getName() + ")");
                complete = (exit == 0);
                if (!complete) {
                    logWarn("listFilesViaShell(" + dir.getName() + "): `ls` exited " + exit
                        + " — treating listing as non-authoritative (" + files.size() + " entries)");
                }
            }

            File[] snapshot;
            synchronized (files) {
                snapshot = files.toArray(new File[0]);
            }
            logDebug("listFilesViaShell: found " + snapshot.length + " files in " + dir.getName()
                + (complete ? "" : " (INCOMPLETE)"));
            return new DirListing(snapshot, complete);
        } catch (Exception e) {
            logWarn("listFilesViaShell failed: " + e.getMessage());
            if (p != null) {
                try { p.destroyForcibly(); } catch (Exception ignored) {}
            }
            return new DirListing(new File[0], false);
        }
    }

    /**
     * Same as {@link #listFilesViaShell(File)} but filtered to a specific
     * extension. Used by the cleanup path so the anchor-collection step
     * picks up the right primary file type for each category.
     */
    private File[] listFilesByExt(File dir, String ext) {
        File[] all = listFilesViaShell(dir);
        if (all == null || all.length == 0) return all;
        java.util.List<File> matched = new java.util.ArrayList<>();
        for (File f : all) {
            if (f.getName().endsWith(ext)) matched.add(f);
        }
        return matched.toArray(new File[0]);
    }

    /**
     * Public mp4-aware listing with the FUSE shell fallback. Mirrors what
     * the legacy {@code RecordingsApiHandler.scanDirectory} did before the
     * SOTA index rewrite — direct {@code listFiles()} returns null on SD
     * card / USB FUSE mounts under daemon UID 2000, and silently dropping
     * that directory leaves the recordings index empty.
     *
     * <p>Used by {@link com.overdrive.app.server.RecordingsIndex} during
     * warmup + reconcile, and by the API handler's {@code hasAnyMp4OnDisk}
     * probe. Returns an empty array (never null) so callers don't need to
     * null-check.
     */
    public File[] listMp4Files(File dir) {
        return listFilesWithFallback(dir, ".mp4");
    }

    public static final class Mp4Listing {
        public final File[] files;
        public final boolean available;
        public final boolean complete;
        // Null for a shell fallback: its MP4 list is not a sidecar snapshot.
        private final Set<String> sidecarNames;

        Mp4Listing(File[] files, boolean available, boolean complete) {
            this(files, available, complete, null);
        }

        Mp4Listing(File[] files, boolean available, boolean complete,
                   Set<String> sidecarNames) {
            this.files = files;
            this.available = available;
            this.complete = complete;
            this.sidecarNames = sidecarNames;
        }

        /** Null means absent in the complete direct listing; otherwise retain the exact stat path. */
        public File resolveSidecar(File sidecar) {
            // Case-insensitive matching is conservative on FAT/exFAT. A false positive
            // only causes the original exact lookup, never hides a sidecar.
            return sidecarNames == null || sidecarNames.contains(
                    sidecar.getName().toLowerCase(java.util.Locale.ROOT)) ? sidecar : null;
        }
    }

    /**
     * MP4 listing with enough status for destructive reconciliation. A partial
     * shell result may add/update rows, but callers must delete missing rows
     * only when {@link Mp4Listing#complete} is true.
     */
    public Mp4Listing listMp4FilesWithStatus(File dir) {
        if (dir == null || !RemovableStorageFs.exists(dir) || !RemovableStorageFs.isDirectory(dir)) {
            return new Mp4Listing(new File[0], false, false);
        }
        java.io.FileFilter recordingFilter = file -> {
            String name = file.getName();
            return name.endsWith(".mp4")
                    || name.regionMatches(true, name.length() - 5, ".json", 0, 5);
        };
        DirListing direct = listFilesDirectWithStatus(dir, recordingFilter, 4_000L);
        java.util.List<File> mp4 = new java.util.ArrayList<>();
        if (direct.complete) {
            Set<String> sidecarNames = new HashSet<>();
            for (File file : direct.files) {
                String name = file.getName();
                if (name.endsWith(".mp4")) mp4.add(file);
                else sidecarNames.add(name.toLowerCase(java.util.Locale.ROOT));
            }
            return new Mp4Listing(mp4.toArray(new File[0]), true, true, sidecarNames);
        }
        DirListing shell = listFilesViaShellChecked(dir);
        for (File file : shell.files) {
            if (file.getName().endsWith(".mp4")) mp4.add(file);
        }
        return new Mp4Listing(mp4.toArray(new File[0]), true, shell.complete);
    }

    static DirListing listFilesDirectWithStatus(
            File dir, java.io.FileFilter filter, long timeoutMs) {
        java.util.concurrent.atomic.AtomicReference<File[]> files =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean finished =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread worker = new Thread(() -> {
            try {
                files.set(RemovableStorageFs.listFiles(dir, filter));
            } catch (Throwable ignored) {
                files.set(null);
            } finally {
                finished.set(true);
            }
        }, "StorageDirectList-" + dir.getName());
        worker.setDaemon(true);
        worker.start();
        try {
            worker.join(Math.max(1L, timeoutMs));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new DirListing(new File[0], false);
        }
        File[] result = files.get();
        return new DirListing(result != null ? result : new File[0],
                finished.get() && result != null);
    }

    /**
     * Completeness-aware variant of {@link #listMp4Files(File)} for callers
     * that DELETE based on absence (RecordingsIndex reconcile). See
     * {@link DirListing} for the contract.
     *
     * <p>Completeness rules:
     * <ul>
     *   <li>dir null / missing / not a directory → empty + NOT complete. A
     *       missing dir is ambiguous — it can mean "volume unmounted", not
     *       "files gone" — so it must never authorize pruning.</li>
     *   <li>Java {@code listFiles()} non-null → complete (the kernel
     *       enumerated the whole dir).</li>
     *   <li>Java returns null (FUSE under daemon UID 2000) → shell fallback;
     *       complete only if the shell listing was complete
     *       (drain finished + exit 0).</li>
     * </ul>
     */
    public DirListing listMp4FilesChecked(File dir) {
        if (dir == null || !RemovableStorageFs.exists(dir) || !RemovableStorageFs.isDirectory(dir)) {
            return new DirListing(new File[0], false);
        }
        java.io.FileFilter filter = f -> f.getName().endsWith(".mp4");
        File[] files = RemovableStorageFs.listFiles(dir, filter);
        if (files != null) {
            return new DirListing(files, true);
        }
        // FUSE returned null — shell ls, filter in-process, propagate the
        // shell listing's completeness verdict.
        DirListing all = listFilesViaShellChecked(dir);
        java.util.List<File> matched = new java.util.ArrayList<>();
        for (File f : all.files) {
            if (filter.accept(f)) matched.add(f);
        }
        return new DirListing(matched.toArray(new File[0]), all.complete);
    }

    /**
     * Generic FUSE-fallback listing — same shell-ls fallback as
     * {@link #listMp4Files(File)} but for any single suffix or
     * prefix+suffix combination. Used by sidecar-cleanup paths that
     * sweep per-actor thumbs ({@code thumb_<base>_a*.jpg}) and by
     * {@code dir.listFiles(filter)} sites that would otherwise swallow
     * the SD-card / USB null-listing case.
     *
     * <p>Pass null for {@code prefix} to filter on suffix only.
     * Returns an empty array (never null).
     */
    public File[] listFilesWithFallback(File dir, String suffix) {
        return listFilesWithFallback(dir, null, suffix);
    }

    public File[] listFilesWithFallback(File dir, String prefix, String suffix) {
        // NOTE: deliberately do NOT gate on canRead(). On the SD/USB FUSE mount
        // under daemon UID 2000 the dir reads non-readable to Java yet the shell
        // ls fallback below still enumerates it — the same reason the size gate,
        // wipeMediaCategory, sweepOrphanTempFiles and the ensureSpace sidecar
        // sweep guard only on exists()+isDirectory(). A canRead() short-circuit
        // here would skip the listFilesViaShell path and silently no-op the
        // FUSE consumers (e.g. cleanupOrphanedTmpFiles).
        if (dir == null || !RemovableStorageFs.exists(dir) || !RemovableStorageFs.isDirectory(dir)) {
            return new File[0];
        }
        java.io.FileFilter filter = f -> {
            String n = f.getName();
            if (suffix != null && !n.endsWith(suffix)) return false;
            if (prefix != null && !n.startsWith(prefix)) return false;
            return true;
        };
        File[] files = RemovableStorageFs.listFiles(dir, filter);
        if (files == null) {
            // FUSE returned null — shell ls then filter in-process. The
            // listFilesViaShell path doesn't take a filter so we apply it
            // ourselves on the returned array.
            File[] all = listFilesViaShell(dir);
            if (all == null || all.length == 0) return new File[0];
            java.util.List<File> matched = new java.util.ArrayList<>();
            for (File f : all) {
                if (filter.accept(f)) matched.add(f);
            }
            files = matched.toArray(new File[0]);
        }
        return files != null ? files : new File[0];
    }





    // ==================== Event-driven volume refresh ====================
    // (audit: event-driven refresh missing — recovery depended solely on the
    // 15s watchdog.) BEST-EFFORT by design: this daemon's manually-constructed
    // ActivityThread is known to hit "Unable to find app for caller" on some
    // AMS entry points (see CarPropertyBridge), though runtime receivers DO
    // register successfully elsewhere in this process (BydDataCollector's
    // plug-edge receiver). So: try, log the outcome loudly either way, and
    // change nothing else — the watchdog remains the backstop, this only
    // shortens the mount→discovery latency from ≤15s to immediate when it
    // works.
    private final java.util.concurrent.atomic.AtomicBoolean mediaReceiverRegistered =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** Idempotent; called from startSdCardWatchdog (daemon lifecycle hook). */
    private void registerMediaEventReceiverIfPossible() {
        if (!mediaReceiverRegistered.compareAndSet(false, true)) return;
        try {
            android.content.Context ctx = com.overdrive.app.daemon.CameraDaemon.getAppContext();
            if (ctx == null) {
                // UI process / early boot — retry on a later watchdog re-arm.
                mediaReceiverRegistered.set(false);
                return;
            }
            android.content.IntentFilter filter = new android.content.IntentFilter();
            filter.addAction(android.content.Intent.ACTION_MEDIA_MOUNTED);
            filter.addAction(android.content.Intent.ACTION_MEDIA_EJECT);
            filter.addAction(android.content.Intent.ACTION_MEDIA_UNMOUNTED);
            filter.addAction(android.content.Intent.ACTION_MEDIA_REMOVED);
            filter.addAction(android.content.Intent.ACTION_MEDIA_BAD_REMOVAL);
            filter.addDataScheme("file");
            ctx.registerReceiver(new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(android.content.Context c, android.content.Intent intent) {
                    logInfo("Media event: " + intent.getAction() + " " + intent.getData()
                        + " — scheduling volume refresh");
                    // Never do mount/discovery work on the broadcast thread —
                    // the refresh takes mountLock and probes the FS.
                    //
                    // Full refreshSdCard(), NOT bare discoverVolumes() (audit:
                    // media events updated detection but not usable
                    // directories). Discovery alone commits only
                    // paths/availability — the per-volume dir fields and the
                    // active-directory resolution are separate steps, so a
                    // hot-mount landed as available=true with null dir fields
                    // (active storage stuck on internal, and the watchdog sees
                    // a healthy mount so it never re-initializes), and an
                    // eject left active dirs pointing at the removed volume.
                    // refreshSdCard = discovery (with the centralized
                    // transition notify) + initSd/UsbDirectories +
                    // updateActiveDirectories + limit reclamp.
                    Thread t = new Thread(() -> {
                        try {
                            refreshSdCard();
                        } catch (Throwable th) {
                            logWarn("Media-event volume refresh failed: " + th.getMessage());
                        }
                    }, "MediaEventRefresh");
                    t.setDaemon(true);
                    t.start();
                }
            }, filter);
            logInfo("Media event receiver registered — event-driven volume refresh active"
                + " (15s watchdog remains the backstop)");
        } catch (Throwable t) {
            // Expected on ROMs where AMS rejects our manual ActivityThread.
            // Leave the latch SET — re-registering would fail identically
            // every watchdog re-arm and spam the log.
            logWarn("Media event receiver registration failed (" + t.getMessage()
                + ") — event-driven refresh unavailable, relying on 15s watchdog");
        }
    }

    private void notifyRecordingsIndexOfStorageChange(String reason) {
        // Daemon-only guard (audit: the "passive" constructor could still start
        // process-local index machinery). discoverVolumes() fires
        // notifyIfVolumeCameOnline on FIRST discovery — before-state fields are
        // false at construction, so a mounted SD/USB reads as "came online" —
        // and without this gate that chain constructs RecordingsIndex and
        // starts FileObserver walks in whichever process built the singleton,
        // including the app-UID UI process (the exact cross-UID H2 hazard the
        // constructor split exists to prevent). Suppressing the daemon's own
        // constructor-time notify is harmless: CameraDaemon kicks off the
        // index warmup right after startDaemonMaintenance(), and every later
        // transition (watchdogs, setters, ACC remounts) fires post-maintenance.
        if (!daemonMaintenanceStarted.get()) {
            logDebug(reason + ": index notify suppressed — daemon maintenance not started"
                + " (passive instance)");
            return;
        }
        try {
            com.overdrive.app.daemon.RecordingsIndexFileWatcher.getInstance().refresh();
        } catch (Throwable t) {
            logWarn(reason + ": RecordingsIndexFileWatcher refresh failed: " + t.getMessage());
        }
        try {
            com.overdrive.app.server.RecordingsIndex.getInstance()
                    .requestReconcile(reason);
        } catch (Throwable t) {
            logWarn(reason + ": RecordingsIndex reconcile request failed: " + t.getMessage());
        }
    }

    // ==================== Cleanup Logic ====================
    
    // Return values of {@link #cleanupGateDuringRecording}: how a caller should
    // proceed when it wants to reap a category.
    /** Encoder idle (or no over-limit) — run the normal UNLIMITED reap. */
    private static final int REAP_FULL = 0;
    /** Encoder writing, usage in the 0–5% over-cap band — run a BOUNDED trim
     *  ({@link #RECORDING_TRIM_MAX_FILES}) so the limit still converges mid-drive
     *  without a disk-writer-starving burst. */
    private static final int REAP_BOUNDED = 1;
    /** Encoder writing, usage under cap (or category empty) — defer to idle drain. */
    private static final int REAP_DEFER = 2;

    /**
     * If a recording is in flight, defer the cleanup so it runs on the next
     * encoder-idle periodic tick. Returns true when deferral happened.
     *
     * <p>Three of the public ensure*Space callers can race the encoder:
     * user-initiated limit changes from the HTTP/IPC settings handlers
     * (QualitySettingsApiHandler, SurveillanceIpcServer, TcpCommandServer).
     * Without this gate, lowering the recordings limit while actively
     * recording triggers a delete burst that contends with the disk
     * writer and produces multi-second eglSwap stalls observed in field
     * logs. The post-save cleanup path has its own gate at
     * onRecordingFileSaved; this generalises the same guard to limit-
     * change paths so the cleanup contract is uniform.
     *
     * <p>Hard-overlimit escape: if usage already exceeds the limit by
     * &gt;5%, deferral is skipped — at that point the encoder will
     * backpressure on disk full anyway, so unblocking storage is the
     * lesser evil. Mirrors the periodic-loop policy.
     *
     * <p>This is the DEFER-OR-FULL gate used by the limit-change / boot / wipe
     * callers. The periodic ticker uses {@link #cleanupGateDuringRecording}
     * instead, which adds the BOUNDED-trim middle state.
     */
    private boolean deferIfEncoderBusy(String deferredKey, long currentSize, long limitBytes) {
        if (!isEncoderWriting()) return false;
        boolean hardOverLimit = limitBytes > 0 && currentSize > limitBytes * 21 / 20;
        if (hardOverLimit) {
            logWarn("Cleanup forced during recording: " + deferredKey + " at "
                + formatSize(currentSize) + "/" + formatSize(limitBytes) + " (HARD)");
            return false;
        }
        deferredCleanupDirs.add(deferredKey);
        logDebug("Cleanup deferred (encoder busy): " + deferredKey + " — will drain on next idle tick");
        return true;
    }

    /**
     * Cleanup-gate for the PERIODIC TICKER while it may be racing the encoder.
     *
     * <p>WHY THIS EXISTS — the "periodic cleanup never frees space" deadlock.
     * {@link #deferIfEncoderBusy} is all-or-nothing: below +5% over cap it DEFERS,
     * and the deferred queue only drains when {@code isEncoderWriting()} is false.
     * During a continuous drive that idle window never opens, and a continuous
     * recorder parks ~1.9% over its cap forever (one ~220 MB segment per ~2 min vs
     * the cap). Result: in the 0–5% band nothing was EVER reaped while driving —
     * the gate fired every 30 s, logged "...recordings at 10.7 GB/10.5 GB", and
     * deleted zero bytes until the volume hit ENOSPC. (The "forced...CRITICAL"
     * tick admitted itself on a disk-critical signal, but then called
     * ensureRecordingsSpace which re-deferred on this same +5% rule with no
     * knowledge of the disk-critical state — so the signal never reached the
     * reaper. Gate disagreement, now closed: the ticker reaps directly via the
     * decision returned here.)
     *
     * <p>Three outcomes:
     * <ul>
     *   <li>{@link #REAP_FULL} — encoder idle, or not over cap: unbounded reap.
     *   <li>{@link #REAP_BOUNDED} — encoder writing AND over cap (any amount up to
     *       +5%): trim a few oldest finalized segments this tick so the limit
     *       converges without a burst. Above +5% also returns FULL (HARD escape).
     *   <li>{@link #REAP_DEFER} — encoder writing and under cap: nothing to do,
     *       mark deferred so an idle drain re-checks.
     * </ul>
     */
    private int cleanupGateDuringRecording(String deferredKey, long currentSize, long limitBytes) {
        if (!isEncoderWriting()) return REAP_FULL;
        if (limitBytes <= 0 || currentSize <= limitBytes) {
            // Under cap (the 90% ticker gate can fire between 90%–100%): nothing to
            // free yet. Mark deferred so the next idle drain revisits if it climbs.
            deferredCleanupDirs.add(deferredKey);
            return REAP_DEFER;
        }
        boolean hardOverLimit = currentSize > limitBytes * 21 / 20;  // >5% over
        // Over cap but ≤5%: bounded trim. Over cap by >5%: full emergency reap.
        return hardOverLimit ? REAP_FULL : REAP_BOUNDED;
    }

    /**
     * Ensure recordings storage is within size limit.
     * Deletes oldest files (across active + inactive + legacy locations)
     * until the total falls under the limit.
     *
     * <p>Defers when the encoder is mid-write (see {@link #deferIfEncoderBusy})
     * unless usage is hard-over-limit, in which case cleanup runs anyway to
     * keep the disk writer from hitting ENOSPC.
     *
     * @param reserveBytes Additional bytes to reserve for new file
     * @return true if cleanup was successful and space is available, or true
     *         when deferred (the deferred-cleanup drain will retry).
     */
    public boolean ensureRecordingsSpace(long reserveBytes) {
        return ensureRecordingsSpace(reserveBytes, null);
    }

    /**
     * Variant that takes an explicit {@code activeDir} so the caller can
     * snapshot it once and pass through. Without this, two volatile reads
     * of {@code recordingsDir} (one in the caller for filename construction,
     * one inside this method for the cleanup target) can disagree if a
     * concurrent storage-type switch swaps volumes between them — the
     * recorder writes the file into the OLD volume while the pre-flight
     * reserve targets the NEW volume.
     *
     * @param activeDir the directory the caller intends to write to. Pass
     *                  {@code null} to use the live {@code recordingsDir}.
     */
    public boolean ensureRecordingsSpace(long reserveBytes, File activeDir) {
        // recordingsCleanupLock serializes recordings-only work — post-save
        // async cleanups, periodic ticks, the reset/wipe path, and the
        // recorder's pre-flight reserve. It does NOT block on the surveillance
        // / proximity / trips locks, so a long boot reap of one category can't
        // starve the recorder's pre-flight in another.
        synchronized (recordingsCleanupLock) {
            File targetDir = (activeDir != null) ? activeDir : recordingsDir;
            // Defer-gate on the EFFECTIVE scope (internal pool + clamped limit during
            // a fallback), matching what ensureSpace will actually enforce — otherwise
            // the combined-pool size vs raw external limit never trips and a near-full
            // internal fallback volume is never reaped while the encoder is writing.
            if (deferIfEncoderBusy(DEFERRED_RECORDINGS, scopedSizeForCategory("recordings"),
                    scopedLimitBytesForCategory("recordings"))) {
                return true;
            }
            return ensureSpace("recordings", getReapableDirs("recordings"), targetDir,
                namePrefixForCategory("recordings"),
                recordingsLimitMb * 1024 * 1024, reserveBytes);
        }
    }

    /**
     * Boot-reap variant: same enforcement as {@link #ensureRecordingsSpace(long, File)}
     * but capped at {@code maxDeletes} anchor deletions so a large one-time backlog
     * (e.g. the boot after proximity joined the recordings pool) is paced instead of
     * burst-deleted during daemon startup. The 30s periodic tick finishes the job.
     */
    private boolean ensureRecordingsSpaceBounded(int maxDeletes) {
        synchronized (recordingsCleanupLock) {
            return ensureSpace("recordings", getReapableDirs("recordings"), recordingsDir,
                namePrefixForCategory("recordings"),
                recordingsLimitMb * 1024 * 1024, 0, maxDeletes);
        }
    }

    /**
     * Recorder-critical-path variant of {@link #ensureRecordingsSpace(long, File)}.
     *
     * <p>WHY THIS EXISTS — the ~9-10 min "recording doesn't start after ACC ON"
     * bug. The full {@code ensureRecordingsSpace} acquires
     * {@code recordingsCleanupLock} and walks/deletes the entire recordings pool
     * down to the configured size limit. On a cold boot that lock is held by the
     * startup reap (constructor → {@code ensureRecordingsSpace(0)}), whose
     * recordings leg can take many minutes on a FUSE-bridged SD/USB volume with
     * thousands of legacy clips (one {@code ls}/{@code rm} shell fork per file).
     * The recorder's pre-flight used to block on that same per-category lock for
     * the WHOLE walk, so {@code RecordingModeManager.activateMode} →
     * {@code pipeline.startRecording()} stalled and the user's drive was silently
     * not recorded until the reap finished. The historical per-category-lock
     * split fixed cross-category starvation but NOT recordings-vs-recordings:
     * boot reap and recorder pre-flight are the same category.
     *
     * <p>THE INSIGHT — the recorder pre-flight only needs ONE guarantee: enough
     * PHYSICAL free space that the next segment won't hit ENOSPC mid-file. That's
     * a {@link android.os.StatFs} question (single ~200µs binder call, no lock, no
     * shell fork), not a category-retention question. Keeping the folder under its
     * configured MB limit is housekeeping that the startup reap, the 30s periodic
     * ticker, AND the post-save cleanup all already enforce OFF the critical path.
     *
     * <p>So: if the target volume already has {@code reserveBytes} free, start
     * recording immediately and hand category-limit retention to the async
     * executor (it serialises behind any in-flight boot reap on the single-thread
     * {@link #asyncCleanupExecutor} — correct ordering, no double-reap contention;
     * and if the encoder is by then writing, {@code deferIfEncoderBusy} defers it
     * to the next idle drain, so it never competes with live muxer writes). Only
     * when the disk is GENUINELY short of physical space do we fall back to the
     * synchronous lock-held reap — the one case where blocking is correct, because
     * we truly cannot write the next segment until space frees.
     *
     * <p>This keeps every existing caller of {@link #ensureRecordingsSpace} (boot
     * reap, periodic ticker, post-save, TCP limit-change, reset/wipe) byte-for-byte
     * unchanged — only the recorder's hot path routes through here.
     *
     * @param reserveBytes physical bytes the next segment needs (recorder passes ~100MB)
     * @param targetDir    the directory the recorder is about to write into
     * @return true once it's safe to start recording (fast-path) or after a
     *         successful synchronous reap; false only if the synchronous reap
     *         could not free enough space.
     */
    public boolean ensureRecordingsSpaceForRecorder(long reserveBytes, File targetDir) {
        File dir = (targetDir != null) ? targetDir : recordingsDir;

        long availableBytes = -1L;
        try {
            // Probe the target dir itself when it exists; otherwise its parent
            // (the dir may not be mkdir'd yet on first boot). StatFs reads the
            // volume the path lives on either way.
            File probeDir = null;
            if (dir != null) {
                probeDir = RemovableStorageFs.exists(dir) ? dir : dir.getParentFile();
            }
            if (probeDir != null && RemovableStorageFs.exists(probeDir)) {
                availableBytes = RemovableStorageFs.statFsAvailableBytes(probeDir.getAbsolutePath());
            }
        } catch (Throwable t) {
            // StatFs throws IllegalArgumentException on an unmounted / half-
            // mounted volume. Treat as "unknown" → fall through to the
            // synchronous reap (which has its own dir-existence guards and is
            // the correct conservative choice when we can't measure free space).
            logWarn("Recorder pre-flight StatFs failed for "
                + (dir != null ? dir.getAbsolutePath() : "null") + ": " + t.getMessage()
                + " — falling back to synchronous reap");
            availableBytes = -1L;
        }

        if (availableBytes >= reserveBytes) {
            // Enough physical space — do NOT block on recordingsCleanupLock
            // (which the boot reap may hold for minutes). Start recording now;
            // hand category-limit retention to the async executor.
            logDebug("Recorder pre-flight fast-path: " + formatSize(availableBytes)
                + " free >= " + formatSize(reserveBytes) + " reserve — starting now, "
                + "deferring retention to async cleanup");
            final File asyncTarget = dir;
            try {
                asyncCleanupExecutor.execute(() -> {
                    try {
                        ensureRecordingsSpace(0, asyncTarget);
                    } catch (Throwable t) {
                        logWarn("Deferred recorder retention reap failed: " + t.getMessage());
                    }
                });
            } catch (Throwable t) {
                // Executor rejected (shutting down) — non-fatal; the 30s
                // periodic ticker and post-save cleanup still enforce the limit.
                logDebug("Could not enqueue deferred retention: " + t.getMessage());
            }
            return true;
        }

        // Genuine physical-space pressure (or StatFs unavailable): we MUST free
        // space before writing, so the synchronous lock-held reap is correct
        // here even if it means waiting on an in-flight reap. The bounded shell
        // forks (listFilesViaShell / deleteFileViaShell) keep each delete from
        // hanging indefinitely while we hold the recorder thread.
        // WARN (not INFO): this is the ONE path that can still block the
        // recorder behind the boot reap on recordingsCleanupLock — the exact
        // mechanism behind the historical "~9-10 min late recording" stall.
        // It is correct to block here (we genuinely cannot write a segment with
        // less than the reserve free), but if this fires repeatedly in the
        // field it means a volume is chronically near-full and recording start
        // is being delayed — so make it loud and timed for diagnosability.
        logWarn("Recorder pre-flight: only "
            + (availableBytes < 0 ? "unknown (StatFs unavailable)" : formatSize(availableBytes))
            + " free (< " + formatSize(reserveBytes) + " reserve) — running "
            + "SYNCHRONOUS lock-held reap before recording (may block behind an "
            + "in-flight boot/periodic reap; this is the near-full-volume fallback)");
        long syncReapStartNs = System.nanoTime();
        boolean ok = ensureRecordingsSpace(reserveBytes, targetDir);
        long syncReapMs = (System.nanoTime() - syncReapStartNs) / 1_000_000L;
        if (syncReapMs > 1_000) {
            logWarn("Recorder pre-flight synchronous reap took " + syncReapMs
                + "ms (freedEnough=" + ok + ") — recording start was delayed by storage cleanup");
        }
        return ok;
    }

    /**
     * Ensure surveillance storage is within size limit.
     * Deletes oldest files (across active + inactive + legacy locations)
     * until the total falls under the limit.
     *
     * @param reserveBytes Additional bytes to reserve for new file
     * @return true if cleanup was successful and space is available
     */
    public boolean ensureSurveillanceSpace(long reserveBytes) {
        synchronized (surveillanceCleanupLock) {
            if (deferIfEncoderBusy(DEFERRED_SURVEILLANCE, scopedSizeForCategory("surveillance"),
                    scopedLimitBytesForCategory("surveillance"))) {
                return true;
            }
            return ensureSpace("surveillance", getReapableDirs("surveillance"), surveillanceDir,
                namePrefixForCategory("surveillance"),
                surveillanceLimitMb * 1024 * 1024, reserveBytes);
        }
    }

    /**
     * Ensure space for a proximity clip. Proximity shares the recordings pool and
     * limit, so this reaps the WHOLE pool: measuring only the proximity dirs against
     * the recordings cap would leave the reserve unenforceable (a 20 MB proximity dir
     * is always "under" a 500 MB cap, even with the recordings dir at 495 MB).
     *
     * @param reserveBytes Additional bytes to reserve for new file
     * @return true if cleanup was successful and space is available
     */
    public boolean ensureProximitySpace(long reserveBytes) {
        synchronized (recordingsCleanupLock) {
            if (deferIfEncoderBusy(DEFERRED_RECORDINGS, scopedSizeForCategory("recordings"),
                    scopedLimitBytesForCategory("recordings"))) {
                return true;
            }
            // activeDir must be recordingsDir, not proximityDir: ensureSpace uses it
            // for the CDR-fallback volume test and the reapedFromInactive flag, and
            // proximityDir resolves without the recordings ENOSPC redirect — so
            // passing it could reap OEM CDR files off a card we no longer write to.
            return ensureSpace("recordings", getReapableDirs("recordings"), recordingsDir,
                namePrefixForCategory("recordings"),
                rawLimitBytesForCategory("recordings"), reserveBytes);
        }
    }

    /**
     * Ensure trips storage is within size limit.
     * Deletes oldest files until the total falls under the limit.
     *
     * @param reserveBytes Additional bytes to reserve for new file
     * @return true if cleanup was successful and space is available
     */
    public boolean ensureTripsSpace(long reserveBytes) {
        synchronized (tripsCleanupLock) {
            reconcileOrphanTripRows();

            if (deferIfEncoderBusy(DEFERRED_TRIPS, scopedSizeForCategory("trips"),
                    scopedLimitBytesForCategory("trips"))) {
                return true;
            }
            return ensureSpace("trips", getReapableDirs("trips"), tripsDir,
                namePrefixForCategory("trips"),
                tripsLimitMb * 1024 * 1024, reserveBytes);
        }
    }

    /**
     * Drop trip DB rows whose backing .jsonl.gz vanished out-of-band, BEFORE any
     * trips-size gate read. The trips limit gate reads the DB
     * SUM(size_bytes+sidecar_size_bytes), but the reaper frees bytes by walking the
     * filesystem. A row whose file vanished (file-manager delete, SD/volume swap, or
     * a crash between TripApiHandler's file-delete and row-delete) keeps the SUM
     * inflated forever: the gate fires every 30 s while the disk walk has nothing to
     * delete, so it never converges. Caller must hold {@code tripsCleanupLock}.
     */
    private void reconcileOrphanTripRows() {
        try {
            com.overdrive.app.trips.TripAnalyticsManager tam =
                    com.overdrive.app.daemon.CameraDaemon.getTripAnalyticsManager();
            com.overdrive.app.trips.TripDatabase db = (tam != null) ? tam.getDatabase() : null;
            // Pass a volume-availability guard so a dropped SD/USB card (where
            // every file reads as missing) can NEVER mass-delete the user's
            // trip history. A row is only reapable if its file is gone AND the
            // volume that holds it is mounted. See deleteRowsWithMissingFiles.
            if (db != null && db.deleteRowsWithMissingFiles(this::isTelemetryVolumeAvailable) > 0) {
                invalidateTripsDbSizeCache();
            }
        } catch (Throwable ignored) {}
    }
    
    /**
     * True iff the storage volume that {@code telemetryPath} lives on is
     * currently mounted and readable — the guard that stops the trips
     * orphan-reconcile from mass-deleting history when an SD/USB card is
     * dropped (every file on an unmounted volume reads as missing).
     *
     * <p>Resolution is DENYLIST-BY-INTERNAL (fail safe toward preservation):
     * return true ONLY for paths we can prove live on internal storage (which is
     * always mounted). Removable roots gate on their live mount probe. ANYTHING
     * else — including a path on a volume whose root we can't currently resolve
     * (e.g. {@code sdCardPath==null} because the card is unmounted, or a
     * {@code /mnt/*} mount point we didn't recognise) — returns false so the row
     * is PRESERVED. The earlier allowlist-by-removable-shape version wrongly fell
     * through to "internal → true" for unrecognised removable mount points (e.g.
     * {@code /mnt/external_sd} from the /proc/mounts fallback), which would
     * mass-delete history on exactly the dropped-card case this guard exists for.
     */
    private boolean isTelemetryVolumeAvailable(String telemetryPath) {
        if (telemetryPath == null || telemetryPath.isEmpty()) return false;

        // Known removable roots, while mounted: gate on the live probe. A card latched
        // as refusing writes fails stat with EIO, so its files only LOOK missing.
        String sd = sdCardPath;
        if (sd != null && !sd.isEmpty() && telemetryPath.startsWith(sd)) {
            return !isWriteFaulted(StorageType.SD_CARD) && isSdCardLikelyMounted();
        }
        String usb = usbPath;
        if (usb != null && !usb.isEmpty() && telemetryPath.startsWith(usb)) {
            return !isWriteFaulted(StorageType.USB) && isUsbLikelyMounted();
        }

        // Provably-internal roots are always available. Only these return true.
        if (telemetryPath.startsWith(INTERNAL_BASE_DIR)
                || telemetryPath.startsWith(LEGACY_APP_FILES_DIR)
                || telemetryPath.startsWith("/storage/emulated")
                || telemetryPath.startsWith("/storage/self")
                || telemetryPath.startsWith("/data/")) {
            return true;
        }

        // Anything else — an unmounted removable root (path under /storage/<uuid>,
        // /mnt/*, etc. whose live root we couldn't match above) — is treated as
        // unavailable so the reconcile PRESERVES the row rather than deleting it.
        return false;
    }

    /**
     * Primary file extension for a category. Cleanup walks files matching
     * this extension as the "anchor" rows; sidecars are pulled in via
     * {@link #sidecarExtensionsForCategory(String)}.
     *
     * @return non-null lowercase extension including the leading dot.
     */
    private static String primaryExtensionForCategory(String category) {
        switch (category) {
            case "recordings":   return ".mp4";
            case "surveillance": return ".mp4";
            case "proximity":    return ".mp4";
            case "trips":        return ".jsonl.gz";
            default:             return ".mp4";
        }
    }

    /** A partial the orphan sweep removes; in surveillance also a clip left under a one-entry hop name. */
    static boolean isSweptPartial(String category, String name, String[] partials) {
        for (String ext : partials) {
            if (name.endsWith(ext)) return true;
        }
        // Left behind by a move to the card that was cut off; every clip folder can have them.
        if (name.startsWith(".surv-rehome-") || name.startsWith(".surv-marker-")) return true;
        return "surveillance".equals(category) && isShortHopName(name);
    }

    /**
     * Partial / orphan extensions that aren't anchors but still consume disk
     * space the user expects to be subject to the limit. These are produced
     * by abnormal exits (SIGKILL between {@code .mp4.tmp} and {@code .mp4}
     * rename, encoder write that left a {@code .broken}, hero-image
     * extraction that left a {@code .jpg.tmp}). Counted by size accounting
     * and {@link #sweepOrphanTempFiles} reaps them with a 10-minute grace
     * window so live writers aren't disturbed.
     *
     * @return possibly empty array of lowercase suffixes (with leading dot
     *         or compound like {@code .mp4.tmp}).
     */
    private static String[] partialExtensionsForCategory(String category) {
        switch (category) {
            // .json.tmp / .srt.tmp: LocationSidecarWriter.writeJsonAtomic and
            // SrtWriter.write both write a <base>.<ext>.tmp then rename; an abnormal
            // exit between write and rename orphans the .tmp next to a cam_/dvr_ clip.
            // .jpg.tmp is in this list because the recordings pool now owns the
            // proximity dirs too (getReapableDirs), and proximity events write a
            // hero thumb. sweepOrphanTempFiles claims each dir once, recordings
            // first, so a partial this list omits would be swept by nothing.
            case "recordings":   return new String[]{".mp4.tmp", ".broken", ".json.tmp", ".srt.tmp", ".jpg.tmp", ".mp4.tmp.jnl"};
            case "surveillance": return new String[]{".mp4.tmp", ".broken", ".jpg.tmp", ".json.tmp", ".srt.tmp", ".mp4.tmp.jnl"};
            // .json.tmp added so the geo-backfill sidecar rewrite (SidecarGeoUpdater,
            // which sweeps proximity dirs too) leaves no unreaped orphan on a
            // SIGKILL in its write→rename window; .jpg.tmp mirrors the surveillance
            // hero-thumb partial since proximity events write the same sidecar/thumb set.
            case "proximity":    return new String[]{".mp4.tmp", ".broken", ".json.tmp", ".jpg.tmp", ".srt.tmp", ".mp4.tmp.jnl"};
            case "trips":        return new String[]{".jsonl.gz.tmp"};
            default:             return new String[]{};
        }
    }

    /**
     * Sidecar extensions that share a stem with the primary file and should
     * be reaped together. Used both for size accounting (so the on-disk
     * footprint matches what the user sees in the UI) and for delete-time
     * orphan cleanup.
     *
     * @return possibly empty array of lowercase extensions (each starting
     *         with a dot), in addition to the primary extension.
     */
    private static String[] sidecarExtensionsForCategory(String category) {
        switch (category) {
            case "recordings":
                // Both cam_*.mp4 AND dvr_*.mp4 (OEM Dashcam) carry geo + subtitle
                // sidecars: LocationSidecarWriter.writeJsonAtomic writes <base>.json
                // and SrtWriter writes <base>.srt for any clip whose
                // inferGeocodingFlow != "surveillance" — i.e. everything that isn't
                // event_* (HardwareEventRecorderGpu:inferGeocodingFlow only special-
                // cases the "event_" prefix). dvr_ clips run through the SAME encoder,
                // so they get dvr_*.json and dvr_*.srt companions too (the old comment
                // claiming "dvr_ aux clips get no .json" was wrong). Both extensions
                // must be in this list or the .srt (and, for dvr_, the .json) leak
                // forever — one per recorded segment — counted by nothing and reaped
                // by nothing. .srt was entirely absent here.
                // .jpg mirrors the surveillance list so a <stem>.jpg hero sibling is
                // accounted and reaped with its anchor. Today only event_* clips get one
                // (ThumbnailBuffer.writeHeroFromSnapshot is called solely from
                // SurveillanceEngineGpu), so for cam_/dvr_/replay_/proximity_ this is
                // inert — kept because proximity is reaped under THIS category, and a
                // hero appearing there later must not become an uncounted orphan. Safe:
                // the prefix gate excludes thumb_*, and the thumbnail CACHE is a
                // subdirectory, which the isFile() walk never descends into.
                return new String[]{".json", ".srt", ".jpg"};
            case "surveillance":
                // event_*: timeline JSON, hero JPG, overlay SRT.
                return new String[]{".json", ".jpg", ".srt"};
            case "proximity":
                // Proximity clips share the recording geo/SRT sidecars and hero preview.
                return new String[]{".json", ".srt", ".jpg"};
            case "trips":
                return new String[]{};
            default:
                return new String[]{};
        }
    }

    /**
     * Strip the primary extension from a file name, leaving the stem used
     * to match sidecars. Handles compound extensions like ".jsonl.gz".
     */
    private static String stemForName(String fileName, String primaryExt) {
        if (fileName.endsWith(primaryExt)) {
            return fileName.substring(0, fileName.length() - primaryExt.length());
        }
        return fileName;
    }

    /**
     * Generic cleanup method that operates across a set of directories.
     *
     * Pools all primary-extension files from every dir (active, inactive
     * mirror, legacy), sorts globally by mtime, and deletes oldest-first
     * (along with each anchor's sidecars) until the combined total is
     * under the limit. This guarantees the user-configured limit is honored
     * across orphan locations after a storage-type switch or after a legacy
     * install left behind clips.
     *
     * Size accounting includes sidecars so the limit reflects the on-disk
     * footprint the user sees in the UI, not just the anchor file's bytes.
     *
     * SOTA: Uses shell fallback for listing/deleting when directory is owned
     * by a different UID than the daemon.
     *
     * <p><b>Fallback scoping (2026-06).</b> When the category's CONFIGURED volume
     * is external but writes are CURRENTLY landing on internal (the external is
     * full or unmounted — {@link #activeTypeForCategory} resolves to INTERNAL while
     * {@link #configuredTypeForCategory} is SD/USB), this method rescopes itself to
     * the INTERNAL volume only and enforces {@link #effectiveReapLimitBytes} (the
     * configured MB clamped to what internal can physically hold). This bounds the
     * fallback internal volume to the SAME configured limit — capped at internal's
     * real capacity so it can't fill to physical-full — WITHOUT auto-deleting the
     * configured external volume's archive while it's merely full/absent (the
     * external dirs are dropped from the reap set, never reaped here). In normal
     * mode (active == configured) the scoping is a no-op and behavior is unchanged.
     *
     * @param category    Category key — recordings/surveillance/proximity/trips.
     * @param dirs        Every directory whose files count toward this limit.
     *                    May contain a mix of active, inactive, and legacy
     *                    paths. Nulls/missing dirs are skipped.
     * @param activeDir   The dir new files will land in. Created if missing
     *                    so the next write doesn't fail.
     * @param limitBytes  Total bytes allowed across all dirs.
     * @param reserveBytes Additional bytes to keep free (subtracted from limit).
     * @return true if cleanup was successful and space is available
     */
    private boolean ensureSpace(String category, List<File> dirs, File activeDir,
                                String namePrefix,
                                long limitBytes, long reserveBytes) {
        // Backward-compatible entry point: no delete budget (full reap to limit).
        // Boot reap, idle drain, post-save cleanup, limit-change, and the HARD
        // over-limit emergency path all want the unbounded behaviour.
        return ensureSpace(category, dirs, activeDir, namePrefix,
            limitBytes, reserveBytes, UNLIMITED_REAP);
    }

    /**
     * As {@link #ensureSpace(String, List, File, String, long, long)} but with a
     * delete budget. {@code maxDeletes <= 0} ({@link #UNLIMITED_REAP}) reaps as many
     * oldest anchors as needed to reach the limit. A positive budget stops after that
     * many anchor deletions — the BOUNDED-TRIM mode used by the periodic tick WHILE
     * the encoder is writing, so a single pass can't fire a large delete-burst that
     * starves the muxer's disk writer (see {@link #RECORDING_TRIM_MAX_FILES}). The
     * orphan-sidecar sweep and the CDR fallback are skipped under a budget — they walk
     * the whole tree and are housekeeping that the next idle/full pass still performs.
     */
    private boolean ensureSpace(String category, List<File> dirs, File activeDir,
                                String namePrefix,
                                long limitBytes, long reserveBytes, int maxDeletes) {
        if (limitBytes == 0) return true; // No Limit: physical-space emergency reaping is independent.
        final boolean budgeted = maxDeletes > 0;
        // Active-volume scoping: if writes have fallen back from a configured
        // external volume onto internal, bound internal to the configured limit
        // (clamped to internal's capacity) and DON'T touch the external archive.
        StorageType activeType = activeTypeForCategory(category);
        StorageType configuredType = configuredTypeForCategory(category);
        if (activeType == StorageType.INTERNAL && configuredType != StorageType.INTERNAL) {
            long configuredMb = configuredLimitMbForCategory(category);
            long effLimitBytes = effectiveReapLimitBytes(StorageType.INTERNAL, configuredMb);
            if (effLimitBytes != limitBytes || dirs.size() != internalScopedDirs(dirs).size()) {
                logInfo(category + " retention scoped to internal fallback volume: limit "
                    + formatSize(limitBytes) + " → effective " + formatSize(effLimitBytes)
                    + " (configured volume " + configuredType + " unavailable/full; not reaping it)");
            }
            limitBytes = effLimitBytes;
            dirs = internalScopedDirs(dirs);
            File internalDir = internalDirForCategory(category);
            if (internalDir != null) activeDir = internalDir;
        } else if (activeType == StorageType.INTERNAL) {
            // Natively-INTERNAL category (configuredType == INTERNAL, so the
            // fallback rescope above did NOT fire). A limit persisted while
            // internal's StatFs transiently read 0 can be up to the 100 GB
            // sentinel; with no clamp here the reaper target would stay at that
            // sentinel on an ~8 GB volume and internal fills to physical-full —
            // the persisted slider value is silently un-enforced. Bound the
            // enforced target to internal's real capacity. effectiveReapLimitBytes
            // also returns the sentinel during the SAME transient zero, so this
            // only bites once StatFs recovers — which is exactly when over-fill
            // matters — giving correct convergence without shrinking on a hiccup.
            limitBytes = Math.min(limitBytes,
                effectiveReapLimitBytes(StorageType.INTERNAL, configuredLimitMbForCategory(category)));
        } else if (activeType != StorageType.INTERNAL) {
            // Active EXTERNAL volume (SD/USB), active == configured (no fallback).
            // A limit persisted while the card was absent — or carried over from a
            // larger card before a swap — can exceed the card (loadConfig + the
            // set*LimitMb setters both clamp through loadTimeCeilingMb, which does
            // not cap a limit for an unmounted external).
            // reclampLimitsToMountedCeilings() only re-clamps on SOME remount paths,
            // so an oversized value can survive on a now-mounted small card. Without a
            // clamp here the reaper target stays at that value on e.g. a 32 GB card,
            // currentSize never exceeds it, the reaper deletes nothing, and the card
            // fills to physical-full — the configured limit silently un-enforced.
            // Bound the enforced target to the active card's real capacity using the
            // LIVE total (activeExternalReapLimitBytes), which treats a transient StatFs
            // zero as "don't shrink" rather than substituting internal's smaller ceiling
            // (which would over-reap the SD card on a FUSE hiccup).
            limitBytes = Math.min(limitBytes,
                activeExternalReapLimitBytes(activeType, configuredLimitMbForCategory(category)));
        }

        // A concurrent No Limit update may have changed the scoped target after the
        // caller captured its original positive byte limit. Never interpret zero as
        // a target of zero bytes (which would delete the entire category).
        if (limitBytes == 0) return true;

        if (activeDir != null && (!RemovableStorageFs.exists(activeDir) || !RemovableStorageFs.isDirectory(activeDir))) {
            RemovableStorageFs.mkdirs(activeDir);
        }

        long targetSize = limitBytes - reserveBytes;
        if (targetSize < 0) targetSize = 0;

        final String primaryExt = primaryExtensionForCategory(category);
        final String[] sidecarExts = sidecarExtensionsForCategory(category);
        final String[] auxPrefixes = auxiliaryPrefixesForCategory(category);

        // Set true when a trips DB row is dropped below so the DB-size cache can
        // be expired after the loop (otherwise the next getTripsSize() returns a
        // stale, inflated SUM and the limit gate never converges).
        boolean tripsRowReaped = false;

        // Collect every reapable anchor file, deduplicated by filename so a
        // clip that exists on both internal and SD card isn't accounted twice.
        // When namePrefix is non-null, restrict to files matching the category
        // (some dirs in the list — typically the flat legacy base — are shared
        // across categories).
        List<File> allFiles = new ArrayList<>();
        Set<String> seenNames = new HashSet<>();
        long currentSize = 0;
        // Aux indexes built below are reused by the delete loop.
        final AuxPass auxPass = new AuxPass();
        for (File dir : dirs) {
            if (dir == null || !RemovableStorageFs.exists(dir) || !RemovableStorageFs.isDirectory(dir)) continue;
            File[] files = RemovableStorageFs.listFiles(dir, (d, name) -> name.endsWith(primaryExt));
            if (files == null) {
                files = listFilesByExt(dir, primaryExt);
            }
            if (files == null) continue;
            // PERF (was O(N^2)): the aux-sidecar accounting below used to call
            // findAuxiliarySiblings(dir, ...) once PER ANCHOR, and that helper
            // does its own full dir.listFiles() every call. Measuring a
            // 1000-clip recordings dir therefore issued 1000 full directory
            // listings — on the FUSE-bridged volumes these dirs live on, each
            // one is an IPC round-trip per entry. Build the aux index ONCE per
            // directory instead and look stems up in it.
            //
            // Only built when the category actually has aux prefixes
            // ("recordings" -> dvr_/replay_, "surveillance" -> thumb_); null
            // otherwise so no listing cost is added for categories without them.
            // Same ownership rule as findAuxiliarySiblings.
            // Build the auxiliary index only if an eligible anchor needs it.
            // Empty directories, wrong-category files and duplicate anchors must
            // not trigger another full FUSE directory enumeration.
            java.util.Map<String, List<File>> auxIndex = null;
            // Entry names of dir, built once on the first anchor: a missing-name stat on
            // vfat scans the whole directory, so absent sidecars are not probed.
            Set<String> sidecarNames = null;
            boolean sidecarNamesBuilt = false;
            for (File f : files) {
                String name = f.getName();
                // Anchor gate. Use nameMatchesCategoryPrefix (primary OR auxiliary
                // prefix), NOT a bare startsWith(namePrefix), so STANDALONE
                // auxiliary clips are reaped as first-class anchors. Concretely:
                // OEM Dashcam DRIVE clips (dvr_<ts>.mp4) live in the recordings
                // dir and are COUNTED toward the limit by getDirectoriesTotalSize
                // (which already uses nameMatchesCategoryPrefix), but they have
                // their own timestamps — never a matching cam_ stem — so the old
                // startsWith("cam") gate excluded them from allFiles entirely.
                // They were counted-but-unreapable: once the cam_ files were under
                // the limit the reaper deleted nothing while dvr_ kept the dir over
                // limit forever (SD filled silently). The aux-sidecar branch below
                // only catches `<aux><anchorStem>_…` siblings (e.g. surveillance
                // thumb_<event>_…), which dvr_ standalone clips never match — hence
                // they were invisible here. Matching them as anchors makes the
                // recordings limit enforceable regardless of cam_/dvr_ mix, and
                // keeps the reaper consistent with the size measurement.
                if (namePrefix != null
                        && !nameMatchesCategoryPrefix(name, namePrefix, auxPrefixes)) continue;
                long anchorLength = regularFileLength(f);
                if (anchorLength < 0) continue;
                if (!seenNames.add(name)) continue;
                allFiles.add(f);
                currentSize += anchorLength;
                if (auxPrefixes.length > 0 && auxIndex == null) {
                    auxIndex = buildAuxiliaryIndex(dir, auxPrefixes);
                    auxPass.indexByDir.put(auxPass.key(category, dir), auxIndex);
                }
                // Add sidecar bytes to the running total so we measure the
                // same on-disk footprint we'd actually free by deleting the
                // anchor + its sidecars below. Two sidecar shapes:
                //   - same-stem siblings: <stem><sidecarExt>  (json/srt/jpg)
                //   - aux-prefix siblings: <auxPrefix><stem>_a<id>*  (per-actor thumbs)
                if (sidecarExts.length > 0 || auxPrefixes.length > 0) {
                    String stem = stemForName(name, primaryExt);
                    if (sidecarExts.length > 0) {
                        if (!sidecarNamesBuilt) {
                            sidecarNames = listLowerCaseNames(dir);
                            // The anchor was just listed: a listing without it is stale or partial.
                            if (sidecarNames != null
                                    && !sidecarNames.contains(name.toLowerCase(java.util.Locale.ROOT))) {
                                sidecarNames = null;
                            }
                            sidecarNamesBuilt = true;
                        }
                        currentSize += sidecarBytes(f.getParentFile(), stem, sidecarExts, sidecarNames);
                    }
                    if (auxPrefixes.length > 0) {
                        // Index lookup instead of a per-anchor directory listing.
                        // Falls back to the direct walk if the index couldn't be
                        // built (listFiles returned null mid-remount), so a flaky
                        // volume degrades to the old behaviour rather than
                        // silently under-counting aux bytes.
                        List<File> auxHits = (auxIndex != null)
                                ? auxIndex.get(stem)
                                : findAuxiliarySiblings(f.getParentFile(), auxPrefixes, stem);
                        if (auxHits != null) {
                            for (File aux : auxHits) {
                                currentSize += RemovableStorageFs.length(aux);
                            }
                        }
                    }
                }
            }
        }

        if (currentSize <= targetSize) {
            return true;  // Already within limit
        }

        if (allFiles.isEmpty()) {
            // We were called because the GATE measured this category OVER its
            // limit (scopedSizeForCategory > scopedLimitBytesForCategory), yet
            // the reaper's own walk found ZERO reapable anchors. On a flaky
            // FUSE-bridged SD/USB volume mid-remount, listFiles() (and the
            // shell-ls fallback) can both return null, so the reaper sees an
            // empty pool, "converges" to nothing, and the gate keeps firing
            // every 30 s with no delete — the silent no-op behind the field
            // report "periodic cleanup never cleans up". Make it loud and
            // measured so this is diagnosable from a single log capture instead
            // of inferred. The next tick re-tries once the volume re-resolves.
            logWarn(category + " over limit (" + formatSize(currentSize) + "/"
                + formatSize(limitBytes) + ") but found NO reapable files in "
                + dirs.size() + " dir(s) — volume listing likely failed (transient "
                + "unmount?); will retry next pass");
            return true;
        }

        // Oldest first (global ordering across all dirs). In the recordings pool,
        // proximity clips are event evidence rather than routine loop footage, so they
        // sort AFTER every cam_/dvr_/replay_ anchor and are only reached once the loop
        // footage is exhausted. Oldest-first within each tier.
        // Sort keys are read once per file, never inside the comparator.
        final java.util.Map<File, Long> mtimeOf = new java.util.HashMap<>(allFiles.size() * 2);
        for (File f : allFiles) mtimeOf.put(f, RemovableStorageFs.lastModified(f));
        Comparator<File> reapOrder = Comparator.comparingLong(f -> mtimeOf.get(f));
        if ("recordings".equals(category)) {
            reapOrder = Comparator.<File>comparingInt(
                    f -> f.getName().startsWith("proximity_") ? 1 : 0)
                .thenComparingLong(f -> mtimeOf.get(f));
        }
        Collections.sort(allFiles, reapOrder);

        // SafeKeep keeps locks, then fresh upload pins, each bounded by a share of this pass's target
        // so it still converges. Empty (and free) when SafeKeep is off.
        final java.util.Set<String> safeKeepRetained =
                com.overdrive.app.safekeep.SafeKeep.retainedAmong(allFiles, targetSize);

        int deletedCount = 0;
        long deletedSize = 0;
        boolean reapedFromInactive = false;
        boolean budgetExhausted = false;

        // Path of the in-flight trip telemetry file, if any. Only honored
        // when reaping the trips category; recordings/surveillance use the
        // encoder-writing probe further down.
        final String protectedTripPath = "trips".equals(category) ? activeTripFilePath : null;

        for (File file : allFiles) {
            if (currentSize <= targetSize) break;

            // Bounded-trim cap: when running WHILE the encoder writes, stop after
            // maxDeletes ANCHOR deletions so this pass can't fire a large delete-
            // burst that contends with the muxer's disk writer. The budget counts
            // ANCHORS (the heavy ~220 MB .mp4 files); each anchor's same-stem
            // sidecars and aux thumbs (KB-scale) ride along uncounted below — their
            // unlink cost is negligible next to the big files the budget exists to
            // pace. The 30 s ticker resumes the trim next pass, so the limit still
            // converges.
            if (budgeted && deletedCount >= maxDeletes) {
                budgetExhausted = true;
                break;
            }

            // Don't unlink a still-being-written trip file. The recorder
            // keeps the GZIPOutputStream open across SAMPLE_INTERVAL_MS ticks;
            // a delete here would orphan every byte buffered after this point.
            if (protectedTripPath != null
                    && protectedTripPath.equals(file.getAbsolutePath())) {
                logDebug("Skipping in-flight trip file: " + file.getName());
                continue;
            }

            if (isSdRehomeGraceProtected(file, category)) {
                continue;
            }
            if (!safeKeepRetained.isEmpty() && safeKeepRetained.contains(file.getAbsolutePath())) {
                continue;
            }

            long fileSize = RemovableStorageFs.length(file);
            try { com.overdrive.app.server.timeline.TimelineLedger.noteDeleting(file, "retention"); } catch (Throwable ignored) { }
            boolean deleted = RemovableStorageFs.delete(file);
            if (!deleted) {
                deleted = deleteFileViaShell(file);
            }

            if (deleted) {
                dropRehomeMarker(file);
                currentSize -= fileSize;
                deletedCount++;
                deletedSize += fileSize;
                if (activeDir == null
                    || !file.getParentFile().getAbsolutePath().equals(activeDir.getAbsolutePath())) {
                    reapedFromInactive = true;
                }
                logInfo("Deleted old file: " + file.getAbsolutePath() + " (" + formatSize(fileSize) + ")");

                // Drop the H2 row immediately. Without this, a limit-driven
                // retention sweep would leave phantom entries until the
                // next 1-hour reconcile — chips and counts would lie for
                // up to an hour. Cheap (single indexed DELETE), no-op for
                // non-recording categories like trips because the index
                // only knows about .mp4 filenames.
                if (file.getName().endsWith(".mp4")) {
                    try {
                        com.overdrive.app.server.RecordingsIndex
                                .getInstance().removeByPath(file.getAbsolutePath());
                    } catch (Throwable ignored) {}
                }

                // Trips anchors live in TripDatabase, not RecordingsIndex. The
                // limit gate reads the DB SUM(size_bytes+sidecar_size_bytes), so
                // a reaped .jsonl.gz whose row survives keeps that SUM (and the
                // gate) permanently inflated — the gate fires every 30s but finds
                // nothing to delete. Drop the row here, mirroring the .mp4 branch
                // above, and flag the DB-size cache for invalidation after the
                // loop so the next getTripsSize() reflects post-reap reality.
                if (file.getName().endsWith(".jsonl.gz")) {
                    try {
                        com.overdrive.app.trips.TripAnalyticsManager tam =
                                com.overdrive.app.daemon.CameraDaemon.getTripAnalyticsManager();
                        com.overdrive.app.trips.TripDatabase db = (tam != null) ? tam.getDatabase() : null;
                        if (db != null && db.deleteByTelemetryPath(file.getAbsolutePath()) > 0) {
                            tripsRowReaped = true;
                        }
                    } catch (Throwable ignored) {}
                }

                // Sidecars share the anchor's stem and are dead weight once
                // the anchor is gone. Walk the registered set instead of the
                // recordings-only ".mp4 → .json" replace().
                if (sidecarExts.length > 0) {
                    String stem = stemForName(file.getName(), primaryExt);
                    for (String ext : sidecarExts) {
                        File sidecar = new File(file.getParentFile(), stem + ext);
                        if (RemovableStorageFs.exists(sidecar)) {
                            long sidecarSize = RemovableStorageFs.length(sidecar);
                            boolean sidecarDeleted = RemovableStorageFs.delete(sidecar);
                            if (!sidecarDeleted) sidecarDeleted = deleteFileViaShell(sidecar);
                            if (sidecarDeleted) {
                                currentSize -= sidecarSize;
                                deletedSize += sidecarSize;
                            }
                        }
                    }
                }

                // Aux-prefix siblings (per-actor thumbs `thumb_<stem>_a<id>*`).
                if (auxPrefixes.length > 0) {
                    String stem = stemForName(file.getName(), primaryExt);
                    for (File aux : auxSiblingsForPass(auxPass, category, file.getParentFile(),
                            auxPrefixes, stem)) {
                        long auxSize = RemovableStorageFs.length(aux);
                        boolean auxDeleted = RemovableStorageFs.delete(aux);
                        if (!auxDeleted) auxDeleted = deleteFileViaShell(aux);
                        if (auxDeleted) {
                            currentSize -= auxSize;
                            deletedSize += auxSize;
                        }
                    }
                }

                // Drop any cached entry the recordings API might still hold.
                try {
                    com.overdrive.app.server.RecordingsApiHandler
                        .invalidateRecordingCache(file.getAbsolutePath());
                } catch (Throwable ignored) {
                    // RecordingsApiHandler may not be loaded in every process.
                }
            } else {
                logWarn("Failed to delete: " + file.getAbsolutePath());
            }
        }

        if (deletedCount > 0) {
            // Mark reporting stats stale after deletion; enforcement still reads
            // through scopedSizeForCategory, independently of this cache.
            invalidateCategorySizeCache(null);
            logInfo("Cleanup complete: deleted " + deletedCount + " files (" + formatSize(deletedSize) + ")"
                + (reapedFromInactive ? " — including orphan/legacy locations" : "")
                + (budgetExhausted ? " — bounded trim (budget=" + maxDeletes
                    + "/tick, still " + formatSize(currentSize - targetSize)
                    + " over; continues next pass)" : ""));
        }

        // Bounded-trim pass stops here: the orphan-sidecar sweep and CDR fallback
        // below both walk the ENTIRE tree (and CDR forks a deep external clean),
        // which is exactly the whole-tree I/O the budget exists to avoid while the
        // encoder is writing. They're pure housekeeping that the next idle/full
        // reap (or the HARD emergency path) still performs, so deferring them keeps
        // the mid-recording pass cheap without losing any cleanup.
        if (budgeted) {
            // Must still expire the trips DB-size cache if we dropped any rows,
            // exactly as the full path does at its tail — otherwise the next
            // getTripsSize() returns the stale (inflated) SUM and the gate keeps
            // firing with nothing to free. No-op for non-trips categories.
            if (tripsRowReaped) invalidateTripsDbSizeCache();
            return currentSize <= targetSize;
        }

        // Orphan-sidecar pass. The collection loop above accumulated every
        // anchor stem in `seenNames`; any sidecar (same-stem .json/.jpg/.srt
        // or aux-prefix `thumb_event_<stem>_a*`) whose stem isn't in that set
        // belongs to an anchor that was deleted in a prior cycle (or by an
        // app-side reset that didn't sweep sidecars). Reap them so per-actor
        // thumbnails / SRT / JSON fragments don't accumulate forever.
        // Skipped when the category has no sidecars or aux prefixes.
        if (sidecarExts.length > 0 || auxPrefixes.length > 0) {
            // Convert anchor-name set to stems for sidecar comparison.
            Set<String> liveStems = new HashSet<>();
            for (String anchorName : seenNames) {
                liveStems.add(stemForName(anchorName, primaryExt));
            }
            // Anchors we just deleted are still in seenNames but their
            // sidecars have already been wiped above; safe to leave them in.
            int orphansDeleted = 0;
            long orphansFreed = 0;
            Set<String> seenSidecarPaths = new HashSet<>();
            for (File dir : dirs) {
                if (dir == null || !RemovableStorageFs.exists(dir) || !RemovableStorageFs.isDirectory(dir)) continue;
                File[] files = RemovableStorageFs.listFiles(dir);
                if (files == null) files = listFilesViaShell(dir);
                if (files == null) continue;
                for (File f : files) {
                    String name = f.getName();
                    // Sidecar candidates may match the primary prefix
                    // (event_xxx.json) OR an aux prefix (thumb_event_xxx_a17.jpg).
                    // The bare thumb_ prefix is narrowed by its parsed owner stem
                    // so a shared-root cam_/proximity_ thumbnail is never reaped here.
                    if (namePrefix != null
                            && (!nameMatchesCategoryPrefix(name, namePrefix, auxPrefixes)
                            || !thumbnailMatchesCategoryPrefix(name, namePrefix))) continue;

                    String stem = null;
                    // Aux-prefix sibling first, since a thumb_event_xxx_a*.jpg
                    // also matches the .jpg sidecar branch — without this
                    // ordering, we'd parse stem as the full minus-".jpg" name
                    // and incorrectly conclude it's an orphan on every tick.
                    String matchedAux = null;
                    for (String aux : auxPrefixes) {
                        if (name.startsWith(aux)) { matchedAux = aux; break; }
                    }
                    if (matchedAux != null) {
                        // Per-actor thumb shape: "<aux><anchorStem>_a<id>[_<rel>].<ext>".
                        // The anchor stem itself can contain underscores
                        // (event_<date>_<time>), so we can't parse with
                        // indexOf('_', auxLen). Find the LAST "_a<digit>" run
                        // and treat everything between aux and that as stem.
                        int auxLen = matchedAux.length();
                        int actorMarker = lastIndexOfActorMarker(name, auxLen);
                        if (actorMarker > auxLen) {
                            stem = name.substring(auxLen, actorMarker);
                        }
                    }
                    // Same-stem sidecar (event_xxx.json/.srt/.jpg) — ALSO the fall-through
                    // for an aux-prefixed name that is NOT a per-actor thumb. Not every aux
                    // prefix is thumb-shaped: "dvr_" (OEM dashcam) is an aux prefix only so
                    // dvr_*.mp4 counts as a recordings ANCHOR, but its sidecars are SAME-STEM
                    // (dvr_<ts>.json from LocationSidecarWriter, dvr_<ts>.srt from SrtWriter —
                    // inferGeocodingFlow treats every non-event_ clip as "recording"). Those
                    // names carry no "_a<digit>" actor marker, so the aux branch above leaves
                    // stem==null and they were skipped forever: counted toward the limit by
                    // getDirectoriesTotalSize yet reaped by nothing once their .mp4 anchor was
                    // gone — a slow recordings leak that keeps the folder above its limit.
                    // Falling through to the same-stem parse recognizes dvr_<ts>.json/.srt as
                    // sidecars of stem dvr_<ts>. Safe for thumb_: real per-actor thumbs always
                    // have the actor marker (parsed above → stem set → this is skipped), and a
                    // live anchor's sidecars are still protected by the liveStems guard below.
                    if (stem == null) {
                        for (String ext : sidecarExts) {
                            if (name.endsWith(ext)) {
                                stem = name.substring(0, name.length() - ext.length());
                                break;
                            }
                        }
                    }
                    if (stem == null) continue;
                    if (!seenSidecarPaths.add(f.getAbsolutePath())) continue;
                    if (liveStems.contains(stem)) continue;  // anchor still around
                    long sz = regularFileLength(f);
                    if (sz < 0) continue;
                    boolean ok = RemovableStorageFs.delete(f);
                    if (!ok) ok = deleteFileViaShell(f);
                    if (ok) {
                        orphansDeleted++;
                        orphansFreed += sz;
                        currentSize -= sz;
                    }
                }
            }
            if (orphansDeleted > 0) {
                // Independent of the anchor loop's deletedCount gate above: when
                // the anchor pass freed nothing but this pass did, that gate never
                // fires and the reported size would keep the reclaimed sidecar
                // bytes. These files are size-counted, so invalidate here too.
                invalidateCategorySizeCache(null);
                logInfo("Sidecar orphans reaped: " + orphansDeleted + " files (" + formatSize(orphansFreed) + ")");
            }
        }

        // If still over limit and the active dir lives on the SD card, fall
        // back to CDR cleanup to free up underlying SD-card space.
        if (currentSize > targetSize
            && sdCardAvailable
            && activeDir != null
            && sdCardPath != null
            && activeDir.getAbsolutePath().startsWith(sdCardPath)) {
            try {
                ExternalStorageCleaner cleaner = ExternalStorageCleaner.getInstance();
                if (cleaner.isEnabled()) {
                    logInfo("Overdrive cleanup insufficient on SD card — triggering CDR cleanup");
                    cleaner.ensureReservedSpace();
                }
            } catch (Exception e) {
                logWarn("CDR fallback cleanup failed: " + e.getMessage());
            }
        }

        // If we dropped any trips DB rows above, expire the DB-size cache so the
        // next getTripsSize() re-queries the post-reap SUM rather
        // than returning the stale (inflated) value that keeps the limit gate
        // from ever converging.
        if (tripsRowReaped) {
            invalidateTripsDbSizeCache();
        }

        return currentSize <= targetSize;
    }

    /** Force the next {@link #getTripsSizeFromDbCached} read to re-query the DB. */
    private synchronized void invalidateTripsDbSizeCache() {
        cachedTripsDbSize = -1;
        cachedTripsDbSizeAt = 0;
    }
    
    /**
     * Find the last "_a<digit>" actor-id marker in a thumb filename. Returns
     * the offset of the underscore in "_a", or -1 if none found within
     * {@code [from, name.length())}. The anchor stem (e.g.
     * {@code event_<date>_<time>}) can contain underscores, so we cannot
     * use the first underscore after the aux prefix.
     */
    private static int lastIndexOfActorMarker(String name, int from) {
        for (int i = name.length() - 2; i >= from; i--) {
            if (name.charAt(i) != '_') continue;
            if (i + 1 >= name.length() || name.charAt(i + 1) != 'a') continue;
            // Require a digit after "_a" so we don't match arbitrary text.
            if (i + 2 < name.length() && Character.isDigit(name.charAt(i + 2))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Owner stem of a per-actor file {@code <aux><stem>_a<id>[_<rel>].<ext>}, or null.
     * Same parse as the orphan pass, so accounting, deletion and orphan reaping agree.
     */
    private static String auxOwnerStem(String name, String aux) {
        int marker = lastIndexOfActorMarker(name, aux.length());
        return marker > aux.length() ? name.substring(aux.length(), marker) : null;
    }

    /** Owner stem -> per-actor files for one directory, from a single listing. Never null. */
    private java.util.Map<String, List<File>> buildAuxiliaryIndex(File dir, String[] auxPrefixes) {
        if (dir == null || auxPrefixes == null || auxPrefixes.length == 0
                || !RemovableStorageFs.isDirectory(dir)) {
            return java.util.Collections.emptyMap();
        }
        File[] files = RemovableStorageFs.listFiles(dir);
        if (files == null) files = listFilesViaShell(dir);
        if (files == null) return java.util.Collections.emptyMap();   // defensive; not reachable today

        java.util.Map<String, List<File>> index = new java.util.HashMap<>();
        for (File f : files) {
            String name = f.getName();
            for (String aux : auxPrefixes) {
                if (!name.startsWith(aux)) continue;
                String owner = auxOwnerStem(name, aux);
                if (owner != null && RemovableStorageFs.isFile(f)) {
                    index.computeIfAbsent(owner, k -> new ArrayList<>()).add(f);
                }
                break;   // first matching aux prefix wins
            }
        }
        return index;
    }

    /** One reap pass's aux lookups: an index per category+directory, built once. */
    private static final class AuxPass {
        final java.util.Map<String, java.util.Map<String, List<File>>> indexByDir = new java.util.HashMap<>();

        String key(String category, File dir) {
            return category + "|" + dir.getAbsolutePath();
        }
    }

    /** {@link #findAuxiliarySiblings} without re-listing {@code dir} for every anchor in the pass. */
    private List<File> auxSiblingsForPass(AuxPass pass, String category, File dir,
                                          String[] auxPrefixes, String stem) {
        if (pass == null || dir == null) return findAuxiliarySiblings(dir, auxPrefixes, stem);
        String key = pass.key(category, dir);
        java.util.Map<String, List<File>> index = pass.indexByDir.get(key);
        if (index == null) {
            index = buildAuxiliaryIndex(dir, auxPrefixes);
            pass.indexByDir.put(key, index);
        }
        List<File> hits = index.get(stem);
        return hits != null ? hits : Collections.emptyList();
    }

    /** Per-actor files owned by exactly {@code stem}, never a {@code <stem>_N} segment's. */
    private List<File> findAuxiliarySiblings(File dir, String[] auxPrefixes, String stem) {
        if (dir == null || auxPrefixes == null || auxPrefixes.length == 0
                || !RemovableStorageFs.isDirectory(dir)) {
            return java.util.Collections.emptyList();
        }
        List<File> hits = new ArrayList<>();
        File[] files = RemovableStorageFs.listFiles(dir);
        if (files == null) files = listFilesViaShell(dir);
        if (files == null) return hits;
        for (File f : files) {
            String name = f.getName();
            for (String aux : auxPrefixes) {
                if (!name.startsWith(aux)) continue;
                if (stem.equals(auxOwnerStem(name, aux)) && RemovableStorageFs.isFile(f)) hits.add(f);
                break;   // first matching aux prefix wins
            }
        }
        return hits;
    }

    /**
     * SOTA: Delete file via shell command when Java delete fails.
     */
    private boolean deleteFileViaShell(File file) {
        if (RemovableStorageFs.isRouted(file)) return RemovableStorageFs.delete(file);
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"rm", file.getAbsolutePath()});
            // Bounded wait — a stuck `rm` on a bad FUSE-bridged external volume
            // would otherwise pin the reap (and any caller holding a per-category
            // cleanup lock) indefinitely. This is the per-file fork the boot reap
            // runs hundreds of times; without a bound, a single hung delete stalls
            // the entire walk. Returns -1 on timeout (treated as "not deleted",
            // matching a non-zero exit) and force-kills the child.
            int exitCode = waitForBounded(p, 4_000, "deleteFileViaShell(" + file.getName() + ")");
            return exitCode == 0;
        } catch (Exception e) {
            logWarn("deleteFileViaShell failed: " + e.getMessage());
            return false;
        }
    }
    
    /**
     * Run cleanup across every category. Each ensureXxxSpace self-acquires
     * its own per-category lock; we no longer hold a single big lock across
     * the four calls. That used to be done so the four passes "appeared
     * atomic" to peers, but no caller relies on that atomicity — the four
     * categories are independent volumes/limits. Removing the big lock lets
     * a per-recording ensureRecordingsSpace overlap with a periodic
     * ensureSurveillanceSpace, which is the common case.
     */
    public void runCleanup() {
        ensureRecordingsSpace(0);
        ensureSurveillanceSpace(0);
        ensureProximitySpace(0);
        ensureTripsSpace(0);
    }
    
    // ==================== Utility ====================
    
    /** Format a byte count using the current formatting locale. */
    public static String formatSize(long bytes) {
        return RecordingSizeFormatter.format(bytes);
    }
    
    public static long getMinLimitMb() {
        return MIN_LIMIT_MB;
    }
    
    // ==================== Event-Driven Cleanup (SOTA) ====================
    
    /** Schedule cleanup after a recording file is closed. */
    public void onRecordingFileSaved() {
        markStorageDirtyForPool("recordings");
        fixDirectoryPermissions(recordingsDir);
        queuePostSaveCleanup("Recording", DEFERRED_RECORDINGS, recordingsCleanupLock,
            () -> recordingsDir);
    }

    /** Schedule cleanup after a surveillance event file is closed. */
    public void onSurveillanceFileSaved() {
        markStorageDirtyForPool("surveillance");
        fixDirectoryPermissions(surveillanceDir);
        queuePostSaveCleanup("Surveillance", DEFERRED_SURVEILLANCE, surveillanceCleanupLock,
            () -> surveillanceDir);
    }

    /** Schedule cleanup of the shared recordings pool after a proximity event. */
    public void onProximityFileSaved() {
        markStorageDirtyForPool("proximity");
        fixDirectoryPermissions(proximityDir);
        queuePostSaveCleanup("Proximity", DEFERRED_RECORDINGS, recordingsCleanupLock,
            () -> recordingsDir);
    }

    /** Schedule cleanup after a trip telemetry file is closed. */
    public void onTripFileSaved() {
        markStorageDirtyForPool("trips");
        fixDirectoryPermissions(tripsDir);
        queuePostSaveCleanup("Trip", DEFERRED_TRIPS, tripsCleanupLock,
            () -> tripsDir);
    }

    /** Defer destructive cleanup during encoder writes; otherwise run it off the save thread. */
    private void queuePostSaveCleanup(String eventName, String category, Object cleanupLock,
                                      Supplier<File> activeDir) {
        // onFileSaved already handles the individual file's permissions and media broadcast.
        if (isEncoderWriting()) {
            deferredCleanupDirs.add(category);
            logDebug(eventName + " file saved during active write — deferring cleanup");
            return;
        }

        asyncCleanupExecutor.execute(() -> {
            synchronized (cleanupLock) {
                try {
                    // A zero limit means no category retention; avoid an unnecessary volume scan.
                    long limitBytes = scopedLimitBytesForCategory(category);
                    if (limitBytes == 0) return;
                    // Measure the active volume only when retention is enabled.
                    long currentSize = scopedSizeForCategory(category);
                    if (currentSize > limitBytes) {
                        logInfo(eventName + " file saved - triggering cleanup (current=" +
                            formatSize(currentSize) + ", limit=" + formatSize(limitBytes) + ")");
                        // Preserve the trips path's raw cap; other save paths use the scoped cap.
                        // Read the live directory under the lock, not when the save was queued.
                        ensureSpace(category, getReapableDirs(category), activeDir.get(),
                            namePrefixForCategory(category),
                            DEFERRED_TRIPS.equals(category) ? tripsLimitMb * 1024 * 1024 : limitBytes, 0);
                    } else {
                        logDebug(eventName + " file saved - within limits (" +
                            formatSize(currentSize) + "/" + formatSize(limitBytes) + ")");
                    }
                } catch (Exception e) {
                    logWarn("Async cleanup after " + eventName + " save: " + e.getMessage());
                }
            }
        });
    }

    /**
     * Fix directory permissions so UI app can read files.
     * Note: chmod doesn't work on Android FUSE filesystem, but we keep Java API calls.
     */
    private void fixDirectoryPermissions(File dir) {
        if (dir != null && RemovableStorageFs.exists(dir)) {
            RemovableStorageFs.setReadable(dir, true, false);
            RemovableStorageFs.setExecutable(dir, true, false);
        }
    }
    
    /**
     * Make all .mp4 files in directory readable by all.
     * Note: chmod doesn't work on Android FUSE filesystem - rely on MediaStore instead.
     */
    private void makeFilesReadable(File dir) {
        if (dir == null || !RemovableStorageFs.exists(dir)) return;
        
        File[] files = RemovableStorageFs.listFiles(dir, (d, name) -> name.endsWith(".mp4"));
        if (files == null) {
            files = listFilesViaShell(dir);
        }
        
        if (files != null) {
            for (File f : files) {
                RemovableStorageFs.setReadable(f, true, false);
            }
        }
    }
    
    /**
     * Make a single file readable by all users.
     * Note: chmod doesn't work on Android FUSE - rely on MediaStore for cross-UID access.
     */
    public void makeFileReadable(File file) {
        if (file == null || !RemovableStorageFs.exists(file)) return;
        RemovableStorageFs.setReadable(file, true, false);
    }
    
    /**
     * Force Android MediaScanner to index a file so it appears in MediaStore
     * and becomes visible to standard apps with READ_EXTERNAL_STORAGE.
     * 
     * CRITICAL: Both methods are required on BYD's Android 10:
     * - `am broadcast MEDIA_SCANNER_SCAN_FILE` refreshes the FUSE permission cache
     *   so that File.listFiles() on SD card paths can see the file. Without this,
     *   the RecordingsApiHandler's scanDirectory() gets incomplete file listings.
     * - `content insert` directly inserts into MediaStore for cross-UID visibility
     *   (needed for the UI app running as a different UID).
     * Both are waited for and bounded: `am broadcast` holds a system_server Binder thread
     * until the receiver returns, so unwaited bursts exhaust the pool and deadlock MediaProvider.
     * Each call is made in-process first (each command boots a Java VM); if that throws, the
     * command runs as before, and one this firmware has no method or class for runs as the
     * command from then on. In-process, the insert first waits up to MEDIA_SCAN_EXEC_TIMEOUT_MS
     * for the broadcast's own scan to add the row, and inserts only if it has not: a row
     * inserted mid-scan fails the scanner's own insert, and the scanner then deletes it.
     *
     * @return false if a command or the in-process broadcast timed out, or could not run
     */
    private boolean broadcastFile(File file) {
        return broadcastFile(file, Build.VERSION.SDK_INT, DEFAULT_SCAN_PROCESS_STARTER,
                com.overdrive.app.util.OptSwitch.on(com.overdrive.app.util.OptSwitch.MEDIA_INDEX)
                        ? InProcessMediaIndex.INSTANCE : null);
    }

    static boolean broadcastFile(File file, int sdkInt, ScanProcessStarter starter) {
        return broadcastFile(file, sdkInt, starter, null);
    }

    /** {@code inProcess} null runs only the shell commands. */
    static boolean broadcastFile(File file, int sdkInt, ScanProcessStarter starter, MediaIndexer inProcess) {
        if (file == null || !RemovableStorageFs.exists(file)) return true;
        
        String path = file.getAbsolutePath();
        if (RemovableStorageFs.isRouted(file)) {
            // The card is mounted only for the driver's user; its MediaStore is reached
            // through the app (the shell's `am` targets the current user, `content` user 0).
            RemovableStorageFs.scanMedia(file);
            return true;
        }
        
        // Method 1: FUSE cache refresh via MediaScanner intent
        // Required for File.listFiles() to work on SD card FUSE paths
        if (!sendScanBroadcast(path, file.getName(), starter, inProcess)) {
            return false;
        }
        
        // Method 2: Direct MediaStore insert for cross-UID visibility (Android 10 only;
        // API 30+ MediaProvider indexes the file from the broadcast itself)
        if (sdkInt < 30 && !insertVideoRow(path, file.getName(), sdkInt, starter, inProcess)) {
            return false;
        }
        
        logDebug("Broadcast file to MediaScanner: " + file.getName());
        return true;
    }

    // An in-process call this firmware has no method or class for (Android 9) never binds: later clips skip it.
    private static volatile boolean scanBroadcastUnbound;
    private static volatile boolean videoInsertUnbound;

    static void resetInProcessIndexForTest() {
        scanBroadcastUnbound = false;
        videoInsertUnbound = false;
    }

    private static boolean unbound(Throwable t) {
        return t instanceof NoSuchMethodException || t instanceof ClassNotFoundException;
    }

    private static boolean sendScanBroadcast(String path, String name, ScanProcessStarter starter,
                                             MediaIndexer inProcess) {
        if (inProcess != null && !scanBroadcastUnbound) {
            try {
                if (inProcess.scanBroadcast(path, MEDIA_SCAN_EXEC_TIMEOUT_MS)) return true;
                // Sent: sending it again through `am` would not finish sooner.
                logWarn("scan-broadcast(" + name + "): not finished after " + MEDIA_SCAN_EXEC_TIMEOUT_MS + "ms");
                return false;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Throwable t) {
                if (unbound(t)) {
                    scanBroadcastUnbound = true;
                    logWarn("scan-broadcast: no in-process call on this firmware, running am from now on: "
                            + describeThrowable(t));
                } else {
                    logWarn("scan-broadcast(" + name + ") in-process failed, running am: " + describeThrowable(t));
                }
            }
        }
        return runBoundedScanCommand(starter, new String[]{
                "am", "broadcast",
                "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
                "-d", "file://" + path
            }, MEDIA_SCAN_EXEC_TIMEOUT_MS, "am-broadcast(" + name + ")");
    }

    private static boolean insertVideoRow(String path, String name, int sdkInt, ScanProcessStarter starter,
                                          MediaIndexer inProcess) {
        if (inProcess != null && !videoInsertUnbound) {
            try {
                inProcess.insertVideo(path, MEDIA_SCAN_EXEC_TIMEOUT_MS);
                return true;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Throwable t) {
                if (unbound(t)) {
                    videoInsertUnbound = true;
                    logWarn("video-insert: no in-process call on this firmware, running content from now on: "
                            + describeThrowable(t));
                } else {
                    logWarn("video-insert(" + name + ") in-process failed, running content: " + describeThrowable(t));
                }
            }
        }
        return runBoundedScanCommand(starter, videoInsertCommand(path, sdkInt),
                MEDIA_SCAN_EXEC_TIMEOUT_MS, "content-insert(" + name + ")");
    }

    static String[] videoInsertCommand(String path, int sdkInt) {
        return new String[]{
                "content", "insert",
                "--uri", InProcessMediaIndex.videoUri(path, sdkInt),
                "--bind", "_data:s:" + path
        };
    }

    /** Names what a reflective call threw, not its InvocationTargetException wrapper. */
    static String describeThrowable(Throwable t) {
        Throwable cause = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null
                ? t.getCause() : t;
        return cause.getClass().getSimpleName() + ": " + cause.getMessage();
    }

    /**
     * Runs one media-scan helper, draining its output on a daemon thread.
     * @return true if it exited within {@code timeoutMs}; on timeout the child is killed
     */
    static boolean runBoundedScanCommand(
            ScanProcessStarter starter,
            String[] command,
            long timeoutMs,
            String label) {
        if (starter == null || command == null || command.length == 0) return false;
        Process p = null;
        Thread drain = null;
        try {
            p = starter.start(command);
            if (p == null) return false;
            try {
                java.io.OutputStream stdin = p.getOutputStream();
                if (stdin != null) stdin.close();
            } catch (Exception ignored) {}
            final Process proc = p;
            drain = new Thread(() -> {
                drainAndCloseStream(proc.getInputStream());
                drainAndCloseStream(proc.getErrorStream());
            }, label + "-drain");
            drain.setDaemon(true);
            drain.start();

            if (!proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                logWarn(label + ": timed out after " + timeoutMs + "ms — killing child");
                proc.destroyForcibly();
                try { proc.waitFor(500, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
                try { drain.join(250); } catch (InterruptedException ignored) {}
                return false;
            }
            try {
                drain.join(250);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (p != null) {
                try { p.destroyForcibly(); } catch (Exception ignored) {}
            }
            return false;
        } catch (Exception e) {
            logWarn("Failed scan helper " + label + ": " + e.getMessage());
            if (p != null) {
                try { p.destroyForcibly(); } catch (Exception ignored) {}
            }
            return false;
        }
    }

    private static void drainAndCloseStream(java.io.InputStream in) {
        if (in == null) return;
        try {
            byte[] buf = new byte[512];
            while (in.read(buf) != -1) {
                // discard: a full pipe must not block the child
            }
        } catch (Exception ignored) {
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }
    
    /**
     * SOTA: Fix permissions and broadcast a single file after it's saved.
     * Call this immediately after closing a video file.
     * @param file The video file that was just saved
     */
    public void onFileSaved(File file) {
        if (file == null || !RemovableStorageFs.exists(file)) {
            logWarn("onFileSaved: file is null or doesn't exist");
            return;
        }
        maybeTopUpFolder(file);

        logInfo("Processing saved file: " + file.getName() + " (" + formatSize(RemovableStorageFs.length(file)) + ")");

        // A clip just landed: only the pools that count it need re-measuring.
        invalidateSizeCacheFor(file);

        // 1. Make file readable by all (chmod 666)
        makeFileReadable(file);

        // 2. Index in MediaStore on the background media-scan thread (one command at a
        // time), then advance the startup watermark so the clip is not re-broadcast.
        final File f = file;
        enqueueMediaScan(() -> {
            try {
                if (broadcastFile(f)) {
                    long mtime = RemovableStorageFs.lastModified(f);
                    if (mtime > 0L) saveLastBroadcastTimestampIfNewer(mtime);
                }
            } catch (Exception e) {
                logWarn("Async broadcastFile error: " + e.getMessage());
            }
        });

        // 3. Trigger appropriate cleanup based on directory
        String path = file.getAbsolutePath();
        if (path.contains(RECORDINGS_SUBDIR)) {
            onRecordingFileSaved();
        } else if (path.contains(SURVEILLANCE_SUBDIR)) {
            onSurveillanceFileSaved();
        } else if (path.contains(PROXIMITY_SUBDIR)) {
            onProximityFileSaved();
        } else if (path.contains(TRIPS_SUBDIR)) {
            onTripFileSaved();
        }

        // SafeKeep (off by default): one volatile read when off; hands off to its own thread when on.
        try {
            com.overdrive.app.safekeep.SafeKeep.onFileSaved(file);
        } catch (Throwable ignored) {
        }

        queueFinalizedSdFallbackClip(file);
    }
    
    // ==================== Periodic Background Cleanup ====================
    
    /**
     * Start periodic cleanup for long recording sessions.
     * Runs every 30 seconds while recording is active.
     */
    public void startPeriodicCleanup() {
        if (cleanupScheduler != null && !cleanupScheduler.isShutdown()) {
            return;  // Already running
        }
        
        // Same tier as asyncCleanupExecutor: the periodic tick must never preempt the disk writer.
        cleanupScheduler = Executors.newSingleThreadScheduledExecutor(
                com.overdrive.app.daemon.DaemonThreads.factory("StorageCleanup", com.overdrive.app.daemon.DaemonThreads.Work.HOUSEKEEPING));
        
        cleanupScheduler.scheduleAtFixedRate(() -> {
            try {
                maybeRetestWriteFaults();  // two volatile reads unless a card is latched
                checkStuckReader();
                checkStuckCardRestart();
                // Don't run un-gated cleanup before the encoder probe is wired.
                // Daemon-init ordering: startPeriodicCleanup() fires early
                // (before pipeline.init), so the first scheduled tick at
                // T+30s could land before the probe is bound and would treat
                // an active recording as "encoder idle" → run the destructive
                // cleanup right through the recording. (Audit P1.)
                if (!probeWired.get()) {
                    logDebug("Periodic cleanup tick skipped — encoder probe not wired yet");
                    return;
                }
                // Self-clear a stale ENOSPC fallback. recordingsEnospcFallbackActive
                // latches true when a mounted-but-full external volume redirects a
                // segment to internal, but it is only re-evaluated by the per-segment
                // recorder probe — so after a full-volume drive ends (recording stops,
                // no more probes), the flag stays true while parked even though
                // surveillance reaps / the user deletes files and the volume frees up.
                // While stale-true getActiveRecordingsStorageType() reports INTERNAL, so
                // the reaper scopes to internal-only and the real external recordings
                // pool is neither measured nor reaped against the configured external
                // limit until the next external recording session. Re-probe the
                // volume recordings is ACTUALLY configured to (cheap StatFs, ~200µs)
                // and clear the flag once it has room again, so this same tick's
                // recordings pass below re-scopes to that pool and enforces its limit.
                //
                // The flag is volume-agnostic (resolveTargetWithEnospcFallback sets it
                // for ANY mounted-but-full external recordings target), so we MUST probe
                // the configured volume — getUsbFreeSpace() for USB, getSdCardFreeSpace()
                // for SD. Probing SD only would leave a USB-configured user stuck-true
                // forever while parked, and would read the wrong volume's free space when
                // both cards are present.
                if (recordingsEnospcFallbackActive) {
                    long extFreeNow = (recordingsStorageType == StorageType.USB)
                        ? getUsbFreeSpace() : getSdCardFreeSpace();
                    if (extFreeNow >= ENOSPC_FALLBACK_RECOVER_BYTES) {
                        recordingsEnospcFallbackActive = false;
                        markStorageDirty();  // idle gate: scoping just moved back to the external pool
                        logInfo("ENOSPC-fallback cleared: " + recordingsStorageType
                            + " now has " + formatSize(extFreeNow)
                            + " free — recordings retention re-scoped to the external pool");
                    }
                }
                // Decide how aggressive this tick is allowed to be, based on
                // whether the encoder is mid-write.
                //
                // OLD POLICY (the bug): while recording, skip the ENTIRE pass
                // unless usage was >5% over a cap; otherwise mark-deferred and
                // return. But a continuous recorder parks ~1.9% over forever and
                // the deferred queue only drains at encoder-idle — which never
                // happens mid-drive — so in the 0–5% band NOTHING ever reaped and
                // the volume overflowed to ENOSPC ("periodic cleanup never frees
                // space"). The full delete-burst the skip was protecting against
                // (19 files / 118 MB → 2.8 s eglSwap stall) is now avoided a
                // different way: the per-category passes below run a BOUNDED trim
                // (≤RECORDING_TRIM_MAX_FILES/tick) while recording, which converges
                // the limit without starving the muxer's disk writer.
                //
                // This block now only: (1) computes the free-disk emergency
                // signal, (2) logs the over-limit state, and (3) decides whether
                // to run the whole-tree idle-only work (deferred drain + orphan
                // tmp sweep) — kept OUT of the steady-state recording path to
                // hold tick I/O low, but still run during a genuine emergency.
                boolean encoderWriting = isEncoderWriting();
                boolean diskCritical = false;

                // Idle dirty-generation gate bookkeeping (set in the idle branch,
                // consumed after the per-category passes complete).
                IdleCleanupGate.Decision idleDecision = null;

                // Scoped size/limit snapshot for recordings/surveillance/proximity,
                // measured ONCE per tick in the recording branch and reused by the
                // per-category passes below (-1 = "measure in the pass"). This avoids
                // a second uncached FUSE directory walk per category per tick while
                // recording. Trips is excluded: it's reconciled (orphan-row drop)
                // right before its pass and is DB-SUM-cached, so it re-reads there.
                // Proximity has no snapshot of its own: its bytes are inside the
                // recordings measurement now, so a separate walk would be pure cost.
                long recBytesSnap = -1, survBytesSnap = -1;
                long recLimSnap = -1, survLimSnap = -1;

                if (encoderWriting) {
                    // Per-dir over-limit ratio (per-category, not MAX(limits)/20),
                    // scoped to each category's ACTIVE volume + effective limit so
                    // an external→internal fallback is measured on internal's pool.
                    long recBytes = scopedSizeForCategory("recordings");
                    long survBytes = scopedSizeForCategory("surveillance");
                    long tripsBytes = scopedSizeForCategory("trips");
                    long recLim = scopedLimitBytesForCategory("recordings");
                    long survLim = scopedLimitBytesForCategory("surveillance");
                    long tripsLim = scopedLimitBytesForCategory("trips");
                    // Hand these same measurements to the per-category passes.
                    recBytesSnap = recBytes;   recLimSnap = recLim;
                    survBytesSnap = survBytes; survLimSnap = survLim;
                    boolean recHard  = recLim   > 0 && recBytes   > recLim   * 21 / 20;  // >5% over OWN limit
                    boolean survHard = survLim  > 0 && survBytes  > survLim  * 21 / 20;
                    boolean tripsHard= tripsLim > 0 && tripsBytes > tripsLim * 21 / 20;

                    // Free-disk emergency: if ANY active volume is critically
                    // low, continuing to write is going to fail anyway. The min
                    // across all categories' active volumes covers the case where
                    // surveillance is on USB while recordings are on internal.
                    // Probe each category's ACTIVE volume (activeTypeForCategory),
                    // not the raw configured volatiles — mirroring scopedSizeForCategory.
                    long minFree = Long.MAX_VALUE;
                    boolean activeExternalDown = false;
                    Set<StorageType> activeTypes = new HashSet<>();
                    activeTypes.add(activeTypeForCategory("recordings"));
                    activeTypes.add(activeTypeForCategory("surveillance"));
                    activeTypes.add(activeTypeForCategory("trips"));
                    activeTypes.add(activeTypeForCategory("proximity"));
                    for (StorageType t : activeTypes) {
                        long f;
                        switch (t) {
                            case SD_CARD: f = getSdCardFreeSpace(); break;
                            case USB:     f = getUsbFreeSpace();    break;
                            case INTERNAL:
                            default:      f = getInternalFreeSpace(); break;
                        }
                        if (f <= 0) {
                            // A 0 reading on an ACTIVE external volume means it is
                            // unmounted/inaccessible (or genuinely 0-free) — treat
                            // that as critical. Internal 0 is a transient StatFs
                            // hiccup, not a definitive signal, so don't latch on it.
                            if (t == StorageType.SD_CARD || t == StorageType.USB) {
                                activeExternalDown = true;
                            }
                            continue;
                        }
                        if (f < minFree) minFree = f;
                    }
                    long sdFree = (minFree == Long.MAX_VALUE) ? 0 : minFree;
                    diskCritical = activeExternalDown
                        || (sdFree > 0 && sdFree < 200L * 1024 * 1024);  // <200MB free

                    boolean hardOverlimit = recHard || survHard || tripsHard || diskCritical;
                    if (hardOverlimit) {
                        // Emergency: log it AND run the idle-only whole-tree work
                        // (orphan tmp sweep) right now — the disk is about to
                        // ENOSPC, so the extra I/O is the lesser evil. The
                        // per-category passes below run a FULL reap (diskCritical
                        // upgrades the bounded trim to full, see the force flag).
                        logWarn("Periodic cleanup forced during recording: "
                            + "rec=" + formatSize(recBytes) + "/" + formatSize(recLim) + (recHard ? " HARD" : "")
                            + " surv=" + formatSize(survBytes) + "/" + formatSize(survLim) + (survHard ? " HARD" : "")
                            + " trips=" + formatSize(tripsBytes) + "/" + formatSize(tripsLim) + (tripsHard ? " HARD" : "")
                            + " sdFree=" + formatSize(sdFree) + (diskCritical ? " CRITICAL" : ""));
                        sweepOrphanTempFiles();
                    }
                    // Soft state (over cap ≤5%, disk healthy): fall through to the
                    // per-category passes, which run a BOUNDED trim. We intentionally
                    // SKIP drainDeferredCleanupIfDue + sweepOrphanTempFiles here to
                    // keep steady-state recording-tick I/O low; both run at idle.
                } else {
                    // Encoder idle: dirty-generation gate (see the field block by
                    // deferredCleanupDirs). A parked car at steady state used to pay
                    // the orphan sweep + two uncached FUSE walks + (when a category
                    // sat in the permanent 90–100% band) a third walk in ensureSpace
                    // EVERY tick, freeing nothing — on a large archive the pass
                    // overran the 30s period and the cleanup thread ran continuously.
                    // Skip all of it unless something could actually have changed:
                    //  - dirty:    a mutation path bumped the generation since the
                    //              last COMPLETED idle pass (save/limit/type/mount/
                    //              fallback);
                    //  - deferred: a recording-time defer is waiting to drain;
                    //  - lowDisk:  StatFs floor breach on an active volume (O(1));
                    //  - backstop: hourly, bounds staleness from out-of-band
                    //              mutations (adb/MTP/other apps).
                    // elapsedRealtime, NOT wall clock (audit): head units get
                    // GPS/NTP time corrections, and a backward jump would
                    // stretch the hourly backstop by the jump amount. The gate
                    // only ever diffs this value, so a monotonic base is safe.
                    idleDecision = idleCleanupGate.evaluate(
                            !deferredCleanupDirs.isEmpty(),
                            android.os.SystemClock.elapsedRealtime(),
                            this::isAnyActiveVolumeLowOnDisk);  // probed lazily, last
                    if (!idleDecision.runPass) {
                        // Steady-state parked tick: O(1). The physical-floor
                        // emergency reap still runs (StatFs probes; walks only
                        // when a volume is genuinely below the floor), so disk
                        // exhaustion protection keeps its 30s cadence.
                        runPhysicalFreeSpaceEmergencyReap();
                        return;
                    }
                    logDebug("Idle cleanup pass: " + idleDecision.reason);
                    // Drain any deferred work first so storage limits re-converge
                    // after a long recording, then sweep orphan .mp4.tmp / .broken /
                    // .jpg.tmp partials (whole-tree walk, safe when idle; otherwise
                    // partials only get reaped at daemon boot).
                    drainDeferredCleanupIfDue();
                    sweepOrphanTempFiles();
                }

                // Standard periodic pass (catches dirs that grew past the limit
                // while the daemon was offline, after a manual limit change, OR —
                // the field "cleanup never frees space" case — that sit over cap
                // for the whole drive because the encoder never goes idle).
                //
                // Each category reaps via runPeriodicCategoryCleanup, which uses
                // cleanupGateDuringRecording to choose FULL / BOUNDED / DEFER and
                // then calls ensureSpace DIRECTLY. This is the fix for the gate
                // disagreement: the old code called ensureXxxSpace here, which
                // re-ran deferIfEncoderBusy and silently re-deferred anything ≤5%
                // over cap — so a continuously-recording car (parked ~1.9% over)
                // never reaped while driving. Reaping directly with a small
                // per-tick budget converges the limit without a disk-writer-
                // starving burst.
                //
                // Scope size+limit to each category's ACTIVE volume + effective
                // (clamped) cap, exactly like the HARD branch above and ensureSpace
                // itself. The scoped helpers are no-ops in normal
                // (active==configured) mode, so non-fallback behavior is unchanged.
                // diskCritical (only ever set while recording) upgrades a bounded
                // trim to a FULL reap: when the volume is about to ENOSPC we want
                // every over-cap category taken all the way down to its limit (and
                // the CDR/external fallback inside ensureSpace re-enabled), not just
                // a few-file trim. Harmless at idle (forceFull is false there).
                final boolean forceFull = diskCritical;

                // PHYSICAL-VOLUME emergency reap — runs BEFORE the per-category
                // passes. This is the fix for the cap-oversubscription deadlock: when
                // the SUM of per-category caps exceeds a shared volume's real capacity,
                // the volume fills to 0-free while every category is under its OWN cap,
                // so the per-category passes below (and the diskCritical/forceFull
                // upgrade) free NOTHING — recordings spill to internal via the ENOSPC
                // fallback and "periodic cleanup never frees space". This pass ignores
                // per-category caps and evicts the globally-oldest clips on any
                // physically-full volume until free space recovers, then the
                // per-category passes run on the freed volume (mostly no-ops). Cheap
                // when healthy: a StatFs free probe per active volume, no FUSE walk
                // unless a volume is actually below the floor. Not gated on
                // encoderWriting — it self-bounds its delete burst while recording.
                runPhysicalFreeSpaceEmergencyReap();

                synchronized (recordingsCleanupLock) {
                    runPeriodicCategoryCleanup("recordings", DEFERRED_RECORDINGS, recordingsDir,
                        forceFull, recBytesSnap, recLimSnap);
                }

                synchronized (surveillanceCleanupLock) {
                    runPeriodicCategoryCleanup("surveillance", DEFERRED_SURVEILLANCE, surveillanceDir,
                        forceFull, survBytesSnap, survLimSnap);
                }

                synchronized (tripsCleanupLock) {
                    // Reconcile orphan rows first (same as ensureTripsSpace) so the
                    // gate's DB-SUM size reflects only bytes that actually exist —
                    // else a vanished-file row keeps the gate firing with nothing
                    // to delete. Pass -1 so the size is re-read AFTER the reconcile
                    // (a pre-reconcile snapshot would be inflated by dropped rows).
                    reconcileOrphanTripRows();
                    runPeriodicCategoryCleanup("trips", DEFERRED_TRIPS, tripsDir, forceFull, -1, -1);
                }

                // No separate proximity pass: the recordings pass above already owns
                // the proximity dirs and enforces the shared cap over the whole pool.
                // A proximity-only pass would measure the narrow dir set against that
                // same wide cap — never firing — while paying two uncached FUSE walks
                // per tick for the privilege.

                // Idle gate completion. Compare-before-clear semantics live in
                // IdleCleanupGate.onPassComplete: the generation is only marked
                // clean if NOTHING bumped it while this pass ran — a save landing
                // mid-pass leaves the flag dirty and the next tick re-runs. The
                // backstop clock always advances. Recording-branch ticks never
                // set idleDecision, so a drive can't mark the parked state clean.
                if (idleDecision != null) {
                    idleCleanupGate.onPassComplete(
                        idleDecision.generationAtStart,
                        android.os.SystemClock.elapsedRealtime());
                }
            } catch (Exception e) {
                logWarn("Periodic cleanup error: " + e.getMessage());
            }
        }, CLEANUP_INTERVAL_SECONDS, CLEANUP_INTERVAL_SECONDS, TimeUnit.SECONDS);
        
        logInfo("Started periodic storage cleanup (interval=" + CLEANUP_INTERVAL_SECONDS + "s)");
    }
    
    /** Drain deferred cleanup on an encoder-idle periodic tick. */
    private void drainDeferredCleanupIfDue() {
        if (deferredCleanupDirs.isEmpty()) return;
        if (isEncoderWriting()) return;
        // Snapshot the pending categories before draining them.
        Set<String> toRun = new HashSet<>(deferredCleanupDirs);
        deferredCleanupDirs.removeAll(toRun);
        logInfo("Draining deferred cleanup: " + toRun);

        drainDeferredCategory(toRun, DEFERRED_RECORDINGS, recordingsCleanupLock,
            () -> recordingsDir, () -> recordingsLimitMb * 1024 * 1024);
        drainDeferredCategory(toRun, DEFERRED_SURVEILLANCE, surveillanceCleanupLock,
            () -> surveillanceDir, () -> surveillanceLimitMb * 1024 * 1024);
        drainDeferredCategory(toRun, DEFERRED_TRIPS, tripsCleanupLock,
            () -> tripsDir, () -> tripsLimitMb * 1024 * 1024);
    }

    private void drainDeferredCategory(Set<String> toRun, String category, Object cleanupLock,
                                       Supplier<File> activeDir, LongSupplier rawLimitBytes) {
        if (!toRun.contains(category)) return;
        try {
            synchronized (cleanupLock) {
                if (scopedSizeForCategory(category) > scopedLimitBytesForCategory(category)) {
                    // Already gated on encoder state; use the raw cap for ensureSpace to scope.
                    ensureSpace(category, getReapableDirs(category), activeDir.get(),
                        namePrefixForCategory(category), rawLimitBytes.getAsLong(), 0);
                }
            }
        } catch (Exception e) {
            // A failure must only requeue this category, not completed work in other pools.
            logWarn("Deferred " + category + " cleanup error: " + e.getMessage());
            deferredCleanupDirs.add(category);
        }
    }

    /**
     * Raw (unscoped) configured limit in BYTES for a category — the value the
     * direct {@link #ensureSpace} callers pass. {@code ensureSpace} re-scopes/clamps
     * it to the active volume internally, so we hand it the raw configured cap here.
     */
    private long rawLimitBytesForCategory(String category) {
        if (configuredLimitMbForCategory(category) == 0) return 0;
        switch (category) {
            case "recordings":   return recordingsLimitMb   * 1024 * 1024;
            case "surveillance": return surveillanceLimitMb * 1024 * 1024;
            // Shares the recordings cap — see configuredLimitMbForCategory.
            case "proximity":    return recordingsLimitMb    * 1024 * 1024;
            case "trips":        return tripsLimitMb         * 1024 * 1024;
            default:             return 0;
        }
    }

    /**
     * One category's periodic-cleanup pass. Caller MUST hold the category's
     * cleanup lock. Mirrors the old per-category block but routes through
     * {@link #cleanupGateDuringRecording} so it reaps DIRECTLY (FULL or BOUNDED)
     * instead of bouncing through {@code ensureXxxSpace}, which would re-defer
     * anything ≤5% over cap while recording — the deadlock this fix removes.
     *
     * @param category    "recordings" | "surveillance" | "proximity" | "trips"
     * @param deferredKey the matching DEFERRED_* key for the idle-drain queue
     * @param activeDir   the live write dir for the category (snapshotted by caller)
     * @param forceFull   when true (disk-critical emergency), reap FULLY even while
     *                    recording instead of a bounded trim — the disk is about to
     *                    ENOSPC, so the extra I/O is the lesser evil.
     * @param preSize     a scoped size already measured this tick, or {@code < 0} to
     *                    measure it here. Lets the recording branch share its single
     *                    {@code scopedSizeForCategory} walk (an uncached FUSE
     *                    directory scan) instead of repeating it — the reaper still
     *                    does its own authoritative re-measure if a gate fires.
     * @param preLimit    a scoped limit already measured this tick, or {@code < 0}.
     */
    private void runPeriodicCategoryCleanup(String category, String deferredKey,
                                            File activeDir, boolean forceFull,
                                            long preSize, long preLimit) {
        // Scope size+limit to the ACTIVE volume + effective (clamped) cap. No-op in
        // normal mode; during an external→internal fallback it measures internal's
        // pool vs internal's cap (see ensureSpace's own scoping). Reuse the caller's
        // snapshot when given (avoids a second FUSE walk per category per tick).
        long currentSize = (preSize >= 0) ? preSize : scopedSizeForCategory(category);
        long limitBytes = (preLimit >= 0) ? preLimit : scopedLimitBytesForCategory(category);
        if (limitBytes <= 0 || currentSize <= limitBytes * 0.9) {  // 90% wake threshold
            return;
        }
        int decision = cleanupGateDuringRecording(deferredKey, currentSize, limitBytes);
        if (decision == REAP_DEFER) {
            // Under cap while recording (90–100% band): nothing over the limit to
            // free yet; the gate already marked it deferred for the next idle drain.
            // (This matches the old recording-time behavior, which also deferred
            // everything ≤5% over while the encoder was writing.)
            return;
        }
        // diskCritical emergency overrides the bounded trim — take it all the way down.
        boolean bounded = (decision == REAP_BOUNDED) && !forceFull;
        logInfo("Periodic cleanup: " + category + " at "
            + formatSize(currentSize) + "/" + formatSize(limitBytes)
            + (bounded ? " — bounded trim while recording (≤" + RECORDING_TRIM_MAX_FILES
                + " files/tick)" : (forceFull && decision == REAP_BOUNDED
                    ? " — full reap (disk critical)" : "")));
        // Reserve 50MB headroom (parity with the old ensureXxxSpace(50MB) calls).
        // Pass the RAW configured cap; ensureSpace re-scopes/clamps it to the
        // active volume just like every other caller.
        ensureSpace(category, getReapableDirs(category), activeDir,
            namePrefixForCategory(category),
            rawLimitBytesForCategory(category), 50 * 1024 * 1024,
            bounded ? RECORDING_TRIM_MAX_FILES : UNLIMITED_REAP);
    }

    /** Live free bytes on the volume backing {@code type} (StatFs availableBytes). */
    private long freeBytesForType(StorageType type) {
        switch (type) {
            case SD_CARD: return getSdCardFreeSpace();
            case USB:     return getUsbFreeSpace();
            case INTERNAL:
            default:      return getInternalFreeSpace();
        }
    }




    private String volumeRootForType(StorageType type) {
        switch (type) {
            case SD_CARD: return sdCardPath;
            case USB:     return usbPath;
            case INTERNAL:
            default:      return INTERNAL_VOLUME_ROOT;
        }
    }

    /**
     * PHYSICAL-VOLUME emergency reaper — the fix for the cap-oversubscription
     * deadlock (see {@link #PHYSICAL_FREE_EMERGENCY_FLOOR_BYTES}).
     *
     * <p>The per-category reaper ({@link #runPeriodicCategoryCleanup} /
     * {@link #cleanupGateDuringRecording}) compares each category ONLY against its
     * own cap, so when the SUM of caps oversubscribes a shared volume, the volume
     * fills to 0-free while every category sits under its own cap and NOTHING is
     * eligible to reap. This method ignores per-category caps entirely: it pools the
     * finalized media clips PHYSICALLY ON {@code volume} across
     * {@link #PHYSICAL_REAP_CATEGORIES}, sorts them STRICTLY oldest-first (global,
     * cross-category — the chosen policy: the single oldest clip on the card goes
     * first regardless of which category it belongs to), and deletes until live free
     * space reaches {@code targetFreeBytes} (or a per-tick budget is hit while the
     * encoder is writing). It does NOT touch per-category caps or the trips DB.
     *
     * <p>Safety: never deletes the encoder's currently-open output (or its {@code
     * .tmp}), never deletes a {@code .tmp} newer than the 10-min grace window, never
     * deletes the in-flight trip file, and only ever deletes finalized anchors +
     * their sidecars. Caller MUST hold all the category cleanup locks (acquired in a
     * fixed order by {@link #runPhysicalFreeSpaceEmergencyReap}) to serialize against
     * the per-category passes and the recorder pre-flight.
     *
     * @return bytes freed on the volume (sum of deleted file lengths).
     */
    private long reapForPhysicalFreeSpace(StorageType volume, long targetFreeBytes) {
        final String volumeRoot = volumeRootForType(volume);
        if (volumeRoot == null) {
            // External volume not currently path-resolved (unmounted mid-swap) —
            // nothing safe to scope; the next tick retries once it re-resolves.
            return 0;
        }

        // Probe the live encoder output so we never unlink the file (or its .tmp)
        // the muxer is currently writing into. Mirrors wipeMediaCategory's probe,
        // but WITHOUT force-stopping the recorder — this is steady-state retention,
        // not a user wipe, so we must not interrupt an active recording.
        String activeEncoderPath = null;
        try {
            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
            if (pipeline != null && pipeline.getRecorder() != null) {
                com.overdrive.app.surveillance.HardwareEventRecorderGpu enc =
                    pipeline.getRecorder().getEncoder();
                if (enc != null) activeEncoderPath = enc.getCurrentOutputPath();
            }
        } catch (Throwable t) {
            logWarn("Physical-free reap: encoder-path probe threw: " + t.getMessage());
        }
        final String protEncoderPath = activeEncoderPath;
        final String protEncoderTmpPath = (activeEncoderPath != null) ? activeEncoderPath + ".tmp" : null;
        final long tmpGraceCutoff = System.currentTimeMillis() - (10L * 60L * 1000L);

        // Pool finalized anchors physically on this volume, tagged with their
        // category (so the right sidecar/aux extensions are reaped alongside).
        List<ReapCandidate> pool = new ArrayList<>();
        Set<String> seenPaths = new HashSet<>();
        for (String category : PHYSICAL_REAP_CATEGORIES) {
            String primaryExt = primaryExtensionForCategory(category);
            String namePrefix = namePrefixForCategory(category);
            String[] auxPrefixes = auxiliaryPrefixesForCategory(category);
            for (File dir : getReapableDirs(category)) {
                if (dir == null || !RemovableStorageFs.exists(dir) || !RemovableStorageFs.isDirectory(dir)) continue;
                // Only dirs physically on the target volume.
                if (!dir.getAbsolutePath().startsWith(volumeRoot)) continue;
                File[] files = RemovableStorageFs.listFiles(dir, (d, name) -> name.endsWith(primaryExt));
                if (files == null) files = listFilesByExt(dir, primaryExt);
                if (files == null) continue;
                for (File f : files) {
                    if (f == null || !RemovableStorageFs.isFile(f)) continue;
                    String name = f.getName();
                    if (namePrefix != null
                            && !nameMatchesCategoryPrefix(name, namePrefix, auxPrefixes)) continue;
                    // De-dup by absolute path so a clip listed under two overlapping
                    // dir entries (active == one of the all-dirs) isn't queued twice.
                    if (!seenPaths.add(f.getAbsolutePath())) continue;
                    pool.add(new ReapCandidate(f, category));
                }
            }
        }

        if (pool.isEmpty()) {
            logWarn("Physical-free reap: " + volume + " critically low ("
                + formatSize(freeBytesForType(volume)) + " free) but found NO reapable "
                + "clips on the volume — listing likely failed (transient unmount?); retry next tick");
            return 0;
        }

        // STRICT oldest-first, globally across categories. SafeKeep user locks sort last: they go only
        // once every unlocked clip is gone, so a full card can never stop the recorder. Lock state is
        // read once per candidate, so the order can't change mid-sort (empty when SafeKeep is off).
        final java.util.Set<ReapCandidate> safeKeepLocked = new java.util.HashSet<>();
        for (ReapCandidate c : pool) {
            if (com.overdrive.app.safekeep.SafeKeep.isLockedForEmergency(c.file)) safeKeepLocked.add(c);
        }
        final java.util.Map<ReapCandidate, Long> mtimeOf = new java.util.HashMap<>(pool.size() * 2);
        for (ReapCandidate c : pool) mtimeOf.put(c, RemovableStorageFs.lastModified(c.file));
        Collections.sort(pool, (a, b) -> {
            boolean la = !safeKeepLocked.isEmpty() && safeKeepLocked.contains(a);
            boolean lb = !safeKeepLocked.isEmpty() && safeKeepLocked.contains(b);
            if (la != lb) return la ? 1 : -1;
            return Long.compare(mtimeOf.get(a), mtimeOf.get(b));
        });
        final AuxPass auxPass = new AuxPass();

        boolean budgeted = isEncoderWriting();
        long freedTotal = 0;
        int deletedAnchors = 0;
        // Budget bounds costly delete WORK (each anchor may fork an `rm` that blocks
        // up to 4s), not just successful frees. On a FUSE-bridged SD under I/O
        // contention — which coincides with isEncoderWriting()==true — File.delete()
        // and the shell fallback can repeatedly return 0; counting only successes
        // would let the loop walk the entire pool, serially forking `rm` and starving
        // the muxer on the same volume. Count every candidate that reaches the delete
        // call (i.e. passed the cheap protection-skips) against the per-tick budget.
        int attempted = 0;
        int consecutiveFails = 0;
        // Wall-clock cap on the time this invocation holds the nested cleanup locks.
        // A degenerate FUSE volume can make each delete fork an `rm` that blocks up to
        // 4 s, so the file-count budget alone permits a ~32 s lock hold that would stall
        // the surveillance trigger path (it now resolves its dir under surveillanceCleanupLock).
        final long reapDeadlineMs = System.currentTimeMillis() + PHYSICAL_REAP_MAX_LOCK_HOLD_MS;
        for (ReapCandidate c : pool) {
            if (freeBytesForType(volume) >= targetFreeBytes) break;
            // Stop once this invocation has spent its time budget — resume next tick.
            // Checked AFTER at least the first candidate so a slow single delete still
            // makes progress; cheap skips below don't consume the budget meaningfully.
            if (attempted > 0 && System.currentTimeMillis() >= reapDeadlineMs) {
                logInfo("Physical-free reap: hit " + PHYSICAL_REAP_MAX_LOCK_HOLD_MS
                    + "ms lock-hold budget on " + volume + " after " + attempted
                    + " delete attempt(s) — continues next tick");
                break;
            }
            // Re-sample the (cheap, lock-free) encoder state once the muxer-protection
            // budget would bind: an encoder that flips idle->writing mid-reap (e.g. a
            // continuous-segment rollover that bypasses the lock-blocking recorder pre-
            // flight) must still be honored, or the per-tick cap goes permanently dead
            // and we walk the whole pool while the muxer contends for the same FUSE
            // volume. Whichever cap is active (writing vs idle), it also bounds the
            // wasted work — forking a doomed `rm` per anchor — on a degenerate volume.
            int cap = (budgeted || (budgeted = isEncoderWriting()))
                ? PHYSICAL_REAP_MAX_FILES : PHYSICAL_REAP_MAX_FILES_IDLE;
            if (attempted >= cap) {
                logInfo("Physical-free reap: bounded to " + cap
                    + " delete attempts/tick (" + (budgeted ? "recording" : "idle")
                    + ") — continues next tick");
                break;
            }
            // A run of zero-free deletes signals a read-only/EROFS or vanished volume
            // where every unlink is a no-op; stop forking doomed rm's over the rest of
            // the pool (the free target can never be reached when nothing frees).
            if (consecutiveFails >= PHYSICAL_REAP_MAX_CONSEC_FAILS) {
                logWarn("Physical-free reap: " + PHYSICAL_REAP_MAX_CONSEC_FAILS
                    + " consecutive deletes freed nothing on " + volume
                    + " (read-only/vanished volume?) — aborting reap, retry next tick");
                break;
            }
            String absPath = c.file.getAbsolutePath();
            // Never the live encoder output / its .tmp companion.
            if (protEncoderPath != null
                    && (absPath.equals(protEncoderPath) || absPath.equals(protEncoderTmpPath))) {
                continue;
            }
            // Never the in-flight trip file (defensive; trips not in the pool).
            if (isProtectedTripFile(c.file)) {
                continue;
            }
            // Never a fresh .tmp partial a writer may still hold open.
            if (c.file.getName().endsWith(".tmp") && RemovableStorageFs.lastModified(c.file) > tmpGraceCutoff) {
                continue;
            }
            if (isSdRehomeGraceProtected(c.file, c.category)) {
                continue;
            }
            attempted++;
            long freed = deleteAnchorAndSidecars(c.file, c.category, reapDeadlineMs, auxPass);
            if (freed > 0) {
                freedTotal += freed;
                deletedAnchors++;
                consecutiveFails = 0;
            } else {
                consecutiveFails++;
            }
        }

        if (deletedAnchors > 0) {
            // Whole finalized clips (+ their size-counted sidecars) are gone, so the
            // reported size/count cache must drop. Once, after the loop — see the
            // note in deleteAnchorAndSidecars. This is REQUIRED here: the emergency
            // reap runs before runPeriodicCategoryCleanup on the same tick, and that
            // pass's own invalidation is gated on ITS deletedCount, which is zero
            // precisely because this pass already freed the space. Categories are
            // mixed across the candidate list, so clear all (null).
            //
            // LOCKING: runPhysicalFreeSpaceEmergencyReap holds ALL THREE cleanup
            // locks (recordings→surveillance→proximity) across this call. Safe
            // because categoryStatCacheLock is a LEAF — invalidateCategorySizeCache
            // only bumps a counter and backdates map entries, acquiring nothing
            // else, and the walk in refreshCategoryStats deliberately runs off-lock.
            // So there is no cleanupLock↔categoryStatCacheLock cycle.
            invalidateCategorySizeCache(null);
            logInfo("Physical-free reap: freed " + formatSize(freedTotal) + " across "
                + deletedAnchors + " clip(s) on " + volume + " — "
                + formatSize(freeBytesForType(volume)) + " free now"
                + (budgeted ? " (bounded trim while recording)" : ""));
        }
        return freedTotal;
    }

    /** A finalized media clip queued for the physical-free reaper, with its category
     *  so the correct sidecar/aux companions are removed alongside the anchor. */
    private static final class ReapCandidate {
        final File file;
        final String category;
        ReapCandidate(File file, String category) { this.file = file; this.category = category; }
    }

    /**
     * Delete one finalized anchor plus its same-stem sidecars and aux-prefix
     * siblings, and drop the matching index/cache rows. Mirrors the per-file work
     * inside {@link #ensureSpace}'s delete loop, factored out for the physical-free
     * reaper. Caller is responsible for in-flight / grace-window protection and for
     * holding the category lock. Returns total bytes freed (anchor + companions).
     */
    private long deleteAnchorAndSidecars(File file, String category) {
        return deleteAnchorAndSidecars(file, category, Long.MAX_VALUE, null);
    }

    /**
     * As {@link #deleteAnchorAndSidecars(File, String)} but bounds the per-anchor
     * lock-hold so a single anchor on a degenerate/hung FUSE volume can't fork many
     * serial 4 s {@code rm}s while all three cleanup locks are held — the exact
     * overrun that would breach {@link #PHYSICAL_REAP_MAX_LOCK_HOLD_MS} and stall the
     * surveillance trigger thread (it resolves its event dir under
     * surveillanceCleanupLock). Two bounds:
     *  - {@code deadlineMs}: once exceeded, the slow shell fallback is skipped for the
     *    remaining sidecars/aux this tick (in-process {@code File.delete()} only — a
     *    hung volume won't free them either, so forking more doomed 4 s rm's only pads
     *    the hold); the reap simply resumes on the next 30 s tick.
     *  - hung-anchor signal: if the anchor itself only deleted via the shell fallback
     *    (its in-process {@code File.delete()} failed), the volume is in trouble, so
     *    its companions also skip the shell fallback this tick.
     *
     * <p>{@code auxPass} (nullable) shares aux lookups across the caller's pass;
     * null re-lists the directory per anchor.
     */
    private long deleteAnchorAndSidecars(File file, String category, long deadlineMs,
                                         AuxPass auxPass) {
        if (isSdRehomeGraceProtected(file, category)) return 0L;
        final String primaryExt = primaryExtensionForCategory(category);
        final String[] sidecarExts = sidecarExtensionsForCategory(category);
        final String[] auxPrefixes = auxiliaryPrefixesForCategory(category);

        long fileSize = RemovableStorageFs.length(file);
        try { com.overdrive.app.server.timeline.TimelineLedger.noteDeleting(file, "free_space"); } catch (Throwable ignored) { }
        boolean deleted = RemovableStorageFs.delete(file);
        // Whether the anchor's fast in-process unlink failed and we had to fall through
        // to (or are about to skip) the bounded shell `rm`. A failed fast unlink is the
        // hung/degenerate-volume signal: don't fork serial 4 s rm's for the companions.
        boolean fastUnlinkFailed = !deleted;
        if (!deleted) deleted = deleteFileViaShell(file);
        if (!deleted) {
            logWarn("Physical-free reap: failed to delete " + file.getAbsolutePath());
            return 0;
        }
        dropRehomeMarker(file);
        long freed = fileSize;
        logInfo("Deleted old file: " + file.getAbsolutePath() + " (" + formatSize(fileSize)
            + ") — physical-free emergency reap [" + category + "]");

        if (file.getName().endsWith(".mp4")) {
            try {
                com.overdrive.app.server.RecordingsIndex.getInstance()
                    .removeByPath(file.getAbsolutePath());
            } catch (Throwable ignored) {}
        }
        if (sidecarExts.length > 0) {
            String stem = stemForName(file.getName(), primaryExt);
            for (String ext : sidecarExts) {
                File sidecar = new File(file.getParentFile(), stem + ext);
                if (RemovableStorageFs.exists(sidecar)) {
                    long sz = RemovableStorageFs.length(sidecar);
                    boolean sd = RemovableStorageFs.delete(sidecar);
                    // Skip the bounded shell fallback once the lock-hold budget is spent
                    // or the anchor signalled a hung volume — either way forking another
                    // 4 s `rm` only pads the hold without freeing space on a wedged FUSE.
                    if (!sd && !fastUnlinkFailed && System.currentTimeMillis() < deadlineMs) {
                        sd = deleteFileViaShell(sidecar);
                    }
                    if (sd) freed += sz;
                }
            }
        }
        if (auxPrefixes.length > 0) {
            String stem = stemForName(file.getName(), primaryExt);
            for (File aux : auxSiblingsForPass(auxPass, category, file.getParentFile(),
                    auxPrefixes, stem)) {
                long sz = RemovableStorageFs.length(aux);
                boolean ad = RemovableStorageFs.delete(aux);
                if (!ad && !fastUnlinkFailed && System.currentTimeMillis() < deadlineMs) {
                    ad = deleteFileViaShell(aux);
                }
                if (ad) freed += sz;
            }
        }
        try {
            com.overdrive.app.server.RecordingsApiHandler.invalidateRecordingCache(file.getAbsolutePath());
        } catch (Throwable ignored) {}
        // NOTE: the reported size/count cache is invalidated ONCE by the caller
        // after its delete loop (see reapForPhysicalFreeSpace), not here per file.
        // Per-file would also be correct but each call bumps statInvalidationSeq,
        // and a loop deleting hundreds of clips would repeatedly supersede any
        // concurrent background walk, forcing it to republish as stale and making
        // the next read re-walk for no benefit.
        return freed;
    }

    /**
     * Sum the bytes of finalized media physically residing on {@code volumeRoot}
     * across {@link #PHYSICAL_REAP_CATEGORIES} — i.e. exactly the pool the
     * physical-free reaper is allowed to delete. Used by
     * {@link #runPhysicalFreeSpaceEmergencyReap} to decide whether reaping media can
     * plausibly recover the free-space deficit, so a volume that is full from
     * NON-media usage (OS / maps / OTA staging / logs on INTERNAL) is left alone
     * instead of progressively bleeding away in-cap user clips it can never satisfy.
     *
     * <p>Counts only the primary anchors (sidecars/aux are small and tracked with the
     * anchor) and matches the same dir / prefix / extension filters the reaper applies,
     * so this is a conservative lower bound on what a reap would actually free. Cheap
     * because it only runs once a volume is already below the emergency floor.
     */
    private long pooledMediaBytesOnVolume(String volumeRoot) {
        if (volumeRoot == null) return 0L;
        long total = 0L;
        Set<String> seenPaths = new HashSet<>();
        for (String category : PHYSICAL_REAP_CATEGORIES) {
            final String primaryExt = primaryExtensionForCategory(category);
            final String namePrefix = namePrefixForCategory(category);
            final String[] auxPrefixes = auxiliaryPrefixesForCategory(category);
            for (File dir : getReapableDirs(category)) {
                if (dir == null || !RemovableStorageFs.exists(dir) || !RemovableStorageFs.isDirectory(dir)) continue;
                if (!dir.getAbsolutePath().startsWith(volumeRoot)) continue;
                File[] files = RemovableStorageFs.listFiles(dir, (d, name) -> name.endsWith(primaryExt));
                if (files == null) files = listFilesByExt(dir, primaryExt);
                if (files == null) continue;
                for (File f : files) {
                    if (f == null) continue;
                    String name = f.getName();
                    if (namePrefix != null
                            && !nameMatchesCategoryPrefix(name, namePrefix, auxPrefixes)) continue;
                    long length = regularFileLength(f);
                    if (length < 0) continue;
                    if (!seenPaths.add(f.getAbsolutePath())) continue;
                    total += length;
                }
            }
        }
        return total;
    }

    /**
     * Entry point for the periodic tick: if any ACTIVE volume backing a media
     * category is physically below {@link #PHYSICAL_FREE_EMERGENCY_FLOOR_BYTES},
     * run {@link #reapForPhysicalFreeSpace} on it. Acquires the category cleanup
     * locks in a FIXED order (recordings → surveillance → proximity) — matching the
     * per-category passes' lock usage — so the cross-category reap can't deadlock
     * against them or the recorder pre-flight. Targets a free-space level above the
     * 200 MB internal-fallback clear threshold so a successful reap also un-latches a
     * stale {@code recordingsEnospcFallbackActive} on the next probe.
     *
     * @return true if any reap freed space (caller may re-snapshot sizes).
     */
    /** A clip just fell back off a full card: free card space now, not on the next 30 s tick. */
    private void requestEarlyEmergencyReap() {
        ScheduledExecutorService scheduler = cleanupScheduler;
        if (scheduler == null || !earlyEmergencyReapQueued.compareAndSet(false, true)) return;
        try {
            scheduler.execute(() -> {
                earlyEmergencyReapQueued.set(false);
                try {
                    // Same precondition as the periodic tick: never reap before the encoder probe is bound.
                    if (probeWired.get()) runPhysicalFreeSpaceEmergencyReap();
                } catch (Throwable t) {
                    logWarn("Early emergency reap failed: " + t.getMessage());
                }
            });
        } catch (Throwable rejected) {
            earlyEmergencyReapQueued.set(false);
        }
    }

    private boolean runPhysicalFreeSpaceEmergencyReap() {
        // The media categories share at most ONE external volume + internal. Build
        // the distinct set of volumes PHYSICALLY backing media right now, driven by
        // each category's CONFIGURED type (normalized for a genuinely-unmounted
        // external → INTERNAL), NOT the ENOSPC-aware active type.
        //
        // Why configured, not active: activeTypeForCategory("recordings") delegates
        // to getActiveRecordingsStorageType(), which is ENOSPC-AWARE — once a
        // mounted-but-FULL external card latches recordingsEnospcFallbackActive, it
        // reports INTERNAL. In a recordings-only-on-external config (surveillance +
        // proximity on INTERNAL), that would collapse the set to {INTERNAL} the
        // instant the latch flips and HIDE the full external card from this reaper —
        // the exact deadlock this pass exists to break (SD stays full, recordings
        // spill to internal forever, the 200 MB self-clear never fires because
        // nothing reaps SD). The physical-volume pass must see the configured
        // external regardless of the latch. normalizeStorageType still folds a
        // genuinely-unmounted external back to INTERNAL (so a transiently-absent
        // archive is never auto-reaped — req 3), and the all-internal config stays a
        // no-op (req 10). The HashSet de-dups the common active==configured case.
        Set<StorageType> volumes = new HashSet<>();
        for (String category : new String[]{"recordings", "surveillance", "proximity"}) {
            StorageType t = normalizeStorageType(configuredTypeForCategory(category));
            // A card latched as refusing writes is backed by internal, like an unmounted one
            // (and deletes on it would free nothing).
            volumes.add(isWriteFaulted(t) ? StorageType.INTERNAL : t);
        }
        // A continuous sentry session stuck on internal writes there too, so watch internal as well.
        if (isContinuousSurveillanceOnInternal()) volumes.add(StorageType.INTERNAL);

        boolean freedAny = false;
        for (StorageType volume : volumes) {
            long free = freeBytesForType(volume);
            // Volume-scaled floor (see physicalFreeEmergencyFloorBytes): ~2 GB
            // on the ~119 GB fleet cards, 512 MB minimum on tiny/unreadable
            // volumes — closes the dead zone where 569 MB free sat above the
            // old flat 512 MB floor while every category was under its own
            // oversubscribed cap and nothing reaped.
            long total = liveVolumeTotalBytes(volume);
            long floor = physicalFreeEmergencyFloorBytes(total);
            // free <= 0 on INTERNAL is a transient StatFs hiccup (don't act); on an
            // external volume it means unmounted/inaccessible (no safe scope) — skip
            // either way, the per-category passes + watchdog handle those.
            if (free <= 0 || free >= floor) continue;

            // Target = 2× floor (hysteresis, same 2:1 ratio as the old fixed
            // 512 MB/1 GB pair), clamped to a fraction of the volume so a tiny
            // card is never reaped toward an unreachable target. Never below
            // the floor (else a reap that can't reach target would loop every
            // tick deleting one clip).
            long target = floor * 2;
            if (total > 0) {
                long quarter = total / 4;
                if (target > quarter) target = Math.max(quarter, floor);
            }

            // MEDIA-FOOTPRINT gate (data-loss guard): only reap when deleting media
            // can PLAUSIBLY recover the deficit. On INTERNAL, freeBytesForType reads
            // whole-filesystem free, which can dip below the floor purely from
            // NON-media pressure (OS / maps / OTA staging / logs). Reaping in-cap
            // clips can never recover that, so without this gate the reaper would
            // bleed away the oldest user clips every 30 s — deleting media the user
            // explicitly kept within cap, and never reaching the target. Pool the
            // media physically on the volume (exactly what the reaper may delete) and
            // skip when it's smaller than the deficit: the per-category caps already
            // bound that media, and non-media pressure is not ours to fix. When media
            // IS the consumer (the oversubscription/ENOSPC-spill case this pass exists
            // for — SD or an oversubscribed internal), the pool dwarfs the deficit, the
            // gate passes, and the deadlock-break is unchanged. Only walked below the
            // floor, so the healthy path stays a cheap StatFs no-op.
            long deficit = target - free;            // > 0 here (free < floor < target)
            long pooledMedia = pooledMediaBytesOnVolume(volumeRootForType(volume));
            if (pooledMedia < deficit) {
                logWarn("Physical-free emergency: " + volume + " at " + formatSize(free)
                    + " free but only " + formatSize(pooledMedia) + " of reapable media on it"
                    + " (deficit " + formatSize(deficit) + ") — pressure is non-media; "
                    + "skipping reap (per-category caps still bound media)");
                continue;
            }

            logWarn("Physical-free emergency: " + volume + " at " + formatSize(free)
                + " free (< " + formatSize(floor)
                + ") — cross-category oldest-first reap to " + formatSize(target));

            // Fixed lock order: recordings → surveillance → proximity. No other path
            // nests these locks, so a consistent acquisition order is deadlock-free.
            synchronized (recordingsCleanupLock) {
                synchronized (surveillanceCleanupLock) {
                    synchronized (proximityCleanupLock) {
                        if (reapForPhysicalFreeSpace(volume, target) > 0) freedAny = true;
                    }
                }
            }
        }
        return freedAny;
    }

    /**
     * Stop periodic cleanup.
     */
    public void stopPeriodicCleanup() {
        if (cleanupScheduler != null) {
            cleanupScheduler.shutdown();
            try {
                if (!cleanupScheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                    cleanupScheduler.shutdownNow();
                }
            } catch (InterruptedException e) {
                cleanupScheduler.shutdownNow();
            }
            cleanupScheduler = null;
            logInfo("Stopped periodic storage cleanup");
        }
    }

    private static void initializeSdMountedLeasePublisher(
            boolean currentlyMounted) {
        if (currentlyMounted) {
            publishSdMountedLease();
            return;
        }

        // Publish a zero capability marker only when no still-live mounted
        // lease exists. A rail can collapse immediately after ACC-off; erasing
        // the last pre-transition proof on that first failed watchdog tick
        // would defeat the entire cross-process contract.
        synchronized (SD_MOUNTED_LEASE_LOCK) {
            java.io.File lease = new java.io.File(SD_MOUNTED_LEASE_FILE);
            long deadline = readSdMountedLeaseDeadline(lease);
            long now = System.currentTimeMillis();
            if (deadline > now && deadline <= now + SD_MOUNTED_LEASE_MS * 5L) {
                return;
            }
            writeSdMountedLeaseLocked(0L);
        }
    }

    private static void publishSdMountedLease() {
        synchronized (SD_MOUNTED_LEASE_LOCK) {
            writeSdMountedLeaseLocked(
                    System.currentTimeMillis() + SD_MOUNTED_LEASE_MS);
        }
    }

    private static long readSdMountedLeaseDeadline(java.io.File lease) {
        if (lease == null || !RemovableStorageFs.isFile(lease)) return Long.MIN_VALUE;
        try {
            byte[] raw = java.nio.file.Files.readAllBytes(lease.toPath());
            return Long.parseLong(new String(
                    raw, java.nio.charset.StandardCharsets.US_ASCII).trim());
        } catch (Throwable ignored) {
            return Long.MIN_VALUE;
        }
    }

    private static void writeSdMountedLeaseLocked(long deadlineMs) {
        try {
            byte[] payload = Long.toString(deadlineMs)
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            java.io.File tmp =
                    new java.io.File(SD_MOUNTED_LEASE_FILE + ".tmp");
            try (java.io.FileOutputStream output =
                         RemovableStorageFs.openOutput(tmp)) {
                output.write(payload);
            }
            java.io.File destination =
                    new java.io.File(SD_MOUNTED_LEASE_FILE);
            if (!RemovableStorageFs.renameTo(tmp, destination)) {
                try (java.io.FileOutputStream output =
                             RemovableStorageFs.openOutput(destination)) {
                    output.write(payload);
                }
                RemovableStorageFs.delete(tmp);
            }
            RemovableStorageFs.setReadable(destination, true, false);
            RemovableStorageFs.setWritable(destination, true, false);
        } catch (Throwable failure) {
            // Missing/unwritable lease makes AccSentryDaemon retain its legacy
            // recovery behavior, so this side channel cannot disable recovery.
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastSdMountedLeaseFailureLogElapsedMs
                    >= SD_MOUNTED_LEASE_FAILURE_LOG_INTERVAL_MS) {
                lastSdMountedLeaseFailureLogElapsedMs = now;
                logWarn("SD mounted lease publish failed: "
                        + failure.getMessage());
            }
        }
    }

    /**
     * Start SD card / USB mount watchdog for sentry mode.
     * Periodically checks if the configured external volume(s) are still
     * mounted and re-mounts them if the system unmounted them (BYD/Android
     * tends to unmount SD when ACC is off; USB drops on bus glitches).
     *
     * Call this when entering sentry mode with an external volume selected.
     * The single watchdog now covers BOTH SD and USB so a USB-only config
     * doesn't go un-watched and silently fall back to internal forever.
     */
    public void startSdCardWatchdog() {
        // Start watchdog if ANY storage type uses SD or USB (not just surveillance).
        // The watchdog keeps the external volume mounted so recordings, events,
        // and trips remain accessible via the HTTP server even when surveillance
        // is suppressed.
        boolean anyOnSd  = surveillanceStorageType == StorageType.SD_CARD ||
                          recordingsStorageType   == StorageType.SD_CARD ||
                          tripsStorageType        == StorageType.SD_CARD;
        boolean anyOnUsb = surveillanceStorageType == StorageType.USB ||
                          recordingsStorageType   == StorageType.USB ||
                          tripsStorageType        == StorageType.USB;
        if (!anyOnSd && !anyOnUsb) {
            logDebug("Volume watchdog not needed - no storage type uses SD or USB");
            return;
        }

        // Best-effort event-driven refresh alongside the polling watchdog —
        // idempotent, and a no-op on ROMs where registration is rejected.
        registerMediaEventReceiverIfPossible();

        stopSdCardWatchdog();  // Stop any existing watchdog first

        // Fresh watchdog session (boot, ACC-OFF arm, or storage-type change):
        // clear the one-time internal-fallback recovery latches so the first
        // remount failure of this session runs its recovery, and reset the
        // failure counters so quiet-log throttling starts clean.
        sdFallbackRecoveryDone = false;
        usbFallbackRecoveryDone = false;
        sdWatchdogConsecutiveFailures = 0;
        usbWatchdogConsecutiveFailures = 0;

        final boolean watchSd = anyOnSd;
        final boolean watchUsb = anyOnUsb;
        if (watchSd) {
            initializeSdMountedLeasePublisher(isSdCardLikelyMounted());
        }

        // Normal: the mount is critical, and recordings wait on it.
        sdCardWatchdog = Executors.newSingleThreadScheduledExecutor(
                com.overdrive.app.daemon.DaemonThreads.factory("VolumeWatchdog", com.overdrive.app.daemon.DaemonThreads.Work.RECORDING_IO));

        sdCardWatchdog.scheduleAtFixedRate(() -> {
            try {
                // Use the cheap layered check (StatFs + canWrite, no shell
                // fork) for the watchdog tick. The expensive `touch+rm`
                // probe in isSdCardMounted() falsely reports unmounted under
                // FUSE binder contention from concurrent dir-walks, kicking
                // off a remount cascade that itself spawns more shell forks
                // and amplifies the contention. The cheap check has zero
                // such side effects.
                //
                // Two-strikes rule: a single negative reading is treated as
                // a transient probe failure. Only after TWO consecutive
                // failures do we fire the remount path. This eliminates
                // the false-positive "card unmounted" log that fires after
                // every UI settings save (when the page reflexively walks
                // the SD via /api/storage/external + /api/recordings/stats).
                // FIX (audit R8, LOW): track whether the SD branch fully
                // executed this tick. We must NOT short-circuit the whole
                // lambda on a first-strike SD failure — the USB branch
                // below has its own independent state machine and a
                // first-strike SD probe failure must not delay USB
                // unmount detection by a full 15s tick. We bypass the
                // SD-handling block via a scoped flag instead of the
                // historical `return;`.
                boolean sdHandled = false;
                boolean sdRemounting = "SD".equals(writeFaultRemountClass);
                boolean sdMountedThisTick =
                        watchSd && isSdCardLikelyMounted();
                if (watchSd && !sdMountedThisTick && !sdRemounting) {
                    sdWatchdogConsecutiveFailures++;

                    // First failure: silent, just record and let the USB
                    // branch still run. (FIX audit R8, LOW: was `return;`)
                    if (sdWatchdogConsecutiveFailures < 2) {
                        logDebug("SD watchdog: first-strike probe failure, deferring to next tick "
                            + "(USB branch still runs)");
                        sdHandled = true;
                    }
                    if (!sdHandled) {

                    // Only log verbosely for the first few failures, then quiet down
                    boolean shouldLog = sdWatchdogConsecutiveFailures <= SD_WATCHDOG_MAX_VERBOSE_FAILURES ||
                                        sdWatchdogConsecutiveFailures % SD_WATCHDOG_QUIET_LOG_INTERVAL == 0;

                    if (shouldLog) {
                        logWarn("SD card watchdog: card unmounted, attempting remount... (attempt #" +
                            sdWatchdogConsecutiveFailures + ")");
                    }

                    // #842: once the card has left the bus (reader dropped off USB / mmc), a remount
                    // can't bring it back; retry every ~5 min instead of every tick, and at once
                    // when it shows up again.
                    boolean sdPhysicallyPresent = isSdCardPhysicallyPresent();
                    if (!shouldAttemptSdRemount(sdWatchdogConsecutiveFailures, sdPhysicallyPresent)) {
                        if (shouldLog) {
                            logWarn(sdAbsentWatchdogMessage(sdWatchdogConsecutiveFailures, sdUnreadableVolumeId));
                        }
                    } else if (ensureSdCardMounted(true, true)) {
                        logInfo("SD card watchdog: remounted successfully after " +
                            sdWatchdogConsecutiveFailures + " attempts");
                        publishSdMountedLease();
                        sdWatchdogConsecutiveFailures = 0;
                        // Re-arm the one-time internal-fallback recovery: the card
                        // is back, so if it drops AGAIN later the failure branch
                        // must run its recovery once more for that new outage.
                        sdFallbackRecoveryDone = false;

                        // Restore SD card directories now that card is back
                        initSdCardDirectories();
                        updateActiveDirectories();

                        // Update running sentry engine's output directory
                        try {
                            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                                com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
                            if (pipeline != null && pipeline.getSentry() != null) {
                                // FIX (audit R1, surveillance freeze): use the
                                // LIVE canonical resolution rather than the
                                // volatile surveillanceDir field. While an arm
                                // session is active, updateActiveDirectories()
                                // skips the surveillance branch, so getSurveillanceDir()
                                // returns the frozen internal-fallback path
                                // captured before enable() — re-pushing it here
                                // would be a no-op and subsequent events would
                                // stay on internal for the whole session.
                                // getLiveSurveillanceDir() resolves the freshly
                                // remounted SD path directly, exactly like the
                                // recordings branch below (R5).
                                File liveSurvDir = getLiveSurveillanceDir();
                                pipeline.getSentry().setEventOutputDir(liveSurvDir);
                                logInfo("SD card watchdog: updated sentry output dir to " +
                                    liveSurvDir.getAbsolutePath());
                            }

                            // Also re-poke the pano recorder if recordings
                            // are configured to land on SD. Without this,
                            // an in-progress pano recording silently
                            // continues writing to the vanished SD mount
                            // path captured at startRecording time —
                            // segments are lost until the next mode toggle.
                            // Only future segments / start-recording calls
                            // pick up the new dir; the in-flight segment is
                            // unrecoverable (encoder's segmentBasePath was
                            // fixed at the segment open).
                            if (pipeline != null && pipeline.getRecorder() != null
                                    && recordingsStorageType == StorageType.SD_CARD) {
                                // FIX (audit R5, LOW): use canonical SD path
                                // directly rather than the volatile recordingsDir
                                // field (which is only swapped by
                                // updateActiveDirectories when no recording is
                                // active — so a hot remount during an in-flight
                                // segment would still read the vanished dir).
                                ResolvedDir rSd = resolveActive(StorageType.SD_CARD,
                                    internalRecordingsDir, sdCardRecordingsDir, usbRecordingsDir,
                                    "recordings");
                                java.io.File newRecordingsDir = (sdCardRecordingsDir != null)
                                    ? sdCardRecordingsDir : rSd.dir;
                                // FIX (audit R2): if the encoder has already
                                // latched writerAbortedCorrupt (SD vanished
                                // mid-segment), the listener bridge in
                                // GpuMosaicRecorder MAY have already cleared
                                // wrapper.recording — but if it didn't fire
                                // (raced, exception path), wrapper.recording
                                // still lies. Belt-and-suspenders: force a
                                // stopRecording() on the wrapper before we
                                // poke setOutputDir. That guarantees
                                // recording=false + recordingActive=false so
                                // RMM's wedge detector + activateMode path
                                // can consume pendingOutputDirOverride on
                                // the very next tick instead of waiting for
                                // ACC OFF/ON or daemon restart.
                                try {
                                    com.overdrive.app.surveillance.HardwareEventRecorderGpu enc =
                                        pipeline.getRecorder().getEncoder();
                                    if (enc != null && enc.isWriterAborted()
                                            && pipeline.getRecorder().isRecording()) {
                                        logWarn("SD card watchdog: encoder writer aborted "
                                            + "but wrapper.recording still true — forcing pipeline.stopRecording()"
                                            + " before setOutputDir to unblock RMM wedge recovery");
                                        // FIX (audit R7, HIGH): pipeline.stopRecording()
                                        // not recorder.stopRecording(); see
                                        // setRecordingsStorageType for full rationale.
                                        // recorder-only stop leaves pipeline.currentMode
                                        // pinned at NORMAL_RECORDING and RMM rejects
                                        // every wedge-retry activateMode forever.
                                        pipeline.stopRecording();
                                    }
                                } catch (Throwable t) {
                                    logWarn("SD card watchdog: writer-abort stop probe failed: "
                                        + t.getMessage());
                                }
                                pipeline.getRecorder().setOutputDir(newRecordingsDir);
                                logInfo("SD card watchdog: pano recorder output dir updated to " +
                                    newRecordingsDir.getAbsolutePath()
                                    + " (in-flight segment may be lost; future segments use new path)");

                                // FIX (audit R7, HIGH): kick RMM resync immediately
                                // so the freshly-cleared currentMode→IDLE state is
                                // re-armed without waiting up to 30s for the next
                                // ticker. Mirrors the setRecordingsStorageType kick.
                                try {
                                    com.overdrive.app.recording.RecordingModeManager rmm =
                                        com.overdrive.app.daemon.CameraDaemon.getRecordingModeManager();
                                    if (rmm != null) {
                                        rmm.resyncFromHardware("sd-watchdog-remount-success");
                                        logInfo("SD card watchdog: kicked RMM resyncFromHardware "
                                            + "to re-arm recording on remounted volume");
                                    }
                                } catch (Throwable rt) {
                                    logWarn("SD card watchdog: RMM resync kick threw: "
                                        + rt.getMessage());
                                }
                            }
                        } catch (Throwable t) {
                            logWarn("SD card watchdog: could not update recorder/sentry dir: " + t.getMessage());
                        }

                        // Re-arm RecordingsIndex against the freshly-mounted
                        // SD dirs + reconcile so existing files on the card
                        // populate the index immediately. Without this, a
                        // hot-mounted SD stays invisible to events.html and
                        // the native fragment until the 1-hour periodic
                        // reconcile.
                        notifyRecordingsIndexOfStorageChange("SD watchdog");
                    } else {
                        // FIX (audit R4): on remount failure, eagerly re-resolve
                        // active directories so recordingsDir / surveillanceDir
                        // fields fall back to internal NOW. Previously this
                        // branch only logged: cleanup + recordings-stats +
                        // pre-flight reserve callers that don't go through
                        // ensureStorageReady continued to hit the vanished SD
                        // path for 30-60s until RMM wedge detection kicked the
                        // pipeline into a fresh start(). Mirrors the success
                        // branch's updateActiveDirectories() call.
                        try {
                            discoverVolumes();
                            updateActiveDirectories();
                            logWarn("SD card watchdog: remount FAILED — fell back active dirs to internal "
                                + "(recordings=" + getRecordingsDir().getAbsolutePath() + ")");
                        } catch (Throwable t) {
                            logWarn("SD card watchdog: remount-failure fallback re-resolve threw: "
                                + t.getMessage());
                        }

                        // FIX (audit R5, HIGH): mirror SUCCESS branch on
                        // FAILURE too. Without this, encoder writer-abort may
                        // not have fired yet (3 disk-write fails needed) OR
                        // FUSE may block the writer indefinitely. Wrapper
                        // recording stays true, recordingsDir stays pinned at
                        // the vanished SD path, setOutputDir is never pushed,
                        // and segments are silently lost until ACC OFF/ON.
                        //
                        // (1) probe writer-aborted+isRecording — if true,
                        //     force stopRecording so wrapper.recording and
                        //     recordingActive synchronously flip false BEFORE
                        //     dir swap.
                        // (2) compute internal-fallback dir directly via
                        //     resolveActive(INTERNAL,...) — bypasses the
                        //     recordingActive-gated recordingsDir field which
                        //     was still pointing at the vanished mount until
                        //     step (1) cleared it.
                        // (3) push setOutputDir(internalFallbackDir) so RMM's
                        //     next start consumes the override and lands on
                        //     internal instead of the dead SD path.
                        //
                        // IDEMPOTENCY: this recovery is a one-time TRANSITION
                        // action. Gate it on sdFallbackRecoveryDone so a card
                        // that stays unmounted (e.g. SD slot unpowered while
                        // parked with USB power off) doesn't re-force-stop the
                        // recorder every 15s — which would prevent any 120s
                        // continuous segment from ever finalizing (zero files
                        // for the whole park). Run it once on the drop, then
                        // skip until a successful remount resets the latch.
                        // The cheap discoverVolumes()/updateActiveDirectories()
                        // re-resolve above STILL runs every tick (truthful paths
                        // for cleanup/stats); only the recorder-disturbing push
                        // is latched.
                        if (sdFallbackRecoveryDone) {
                            // Already moved the recorder to internal for this
                            // outage. Belt-and-suspenders: if a NEW recording
                            // somehow re-armed onto the dead SD path since then
                            // (e.g. a mode toggle), the writer-abort branch below
                            // would have caught it — but in steady state there's
                            // nothing to do. Stay quiet.
                            logDebug("SD card watchdog: internal-fallback recovery already applied "
                                + "this outage — skipping recorder re-push (idempotent)");
                        } else {
                        try {
                            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                                com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
                            if (pipeline != null && pipeline.getRecorder() != null
                                    && recordingsStorageType == StorageType.SD_CARD) {
                                try {
                                    com.overdrive.app.surveillance.HardwareEventRecorderGpu enc =
                                        pipeline.getRecorder().getEncoder();
                                    if (enc != null && enc.isWriterAborted()
                                            && pipeline.getRecorder().isRecording()) {
                                        logWarn("SD card watchdog: remount FAILED + encoder writer aborted "
                                            + "— forcing pipeline.stopRecording before internal-fallback setOutputDir "
                                            + "to unblock RMM wedge recovery");
                                        // FIX (audit R7, HIGH): pipeline.stopRecording()
                                        // not recorder.stopRecording(); see
                                        // setRecordingsStorageType for rationale.
                                        pipeline.stopRecording();
                                    } else if (pipeline.getRecorder().isRecording()
                                            && isInternalRecordingPath(enc == null ? null : enc.getCurrentOutputPath())) {
                                        // A write fault already moved this recording to internal storage.
                                        logInfo("SD card watchdog: remount FAILED, but the recording is already on "
                                            + "internal storage; it keeps going");
                                    } else if (pipeline.getRecorder().isRecording()) {
                                        logWarn("SD card watchdog: remount FAILED while recording — "
                                            + "forcing pipeline.stopRecording so internal-fallback setOutputDir "
                                            + "applies on next start (in-flight segment lost)");
                                        // FIX (audit R7, HIGH): pipeline.stopRecording()
                                        // not recorder.stopRecording(); see
                                        // setRecordingsStorageType for rationale.
                                        pipeline.stopRecording();
                                    }
                                } catch (Throwable t) {
                                    logWarn("SD card watchdog: remount-failure stop probe threw: "
                                        + t.getMessage());
                                }
                                // Resolve INTERNAL directly — bypass the
                                // recordingsDir field which may still be stale
                                // until updateActiveDirectories above swapped it.
                                ResolvedDir rFallback = resolveActive(StorageType.INTERNAL,
                                    internalRecordingsDir, sdCardRecordingsDir, usbRecordingsDir,
                                    "recordings");
                                java.io.File internalFallbackDir = rFallback.dir;
                                if (internalFallbackDir != null) {
                                    pipeline.getRecorder().setOutputDir(internalFallbackDir);
                                    // Latch: recovery applied for this outage.
                                    // Reset on a successful remount (below).
                                    sdFallbackRecoveryDone = true;
                                    logWarn("SD card watchdog: remount FAILED — pushed pano recorder dir "
                                        + "to INTERNAL fallback " + internalFallbackDir.getAbsolutePath()
                                        + " (future segments land on internal until SD recovers; "
                                        + "recovery latched — won't re-disrupt recording on later failed ticks)");

                                    // FIX (audit R7, HIGH): kick RMM resync to
                                    // re-arm recording on the internal fallback
                                    // immediately, instead of waiting up to 30s.
                                    try {
                                        com.overdrive.app.recording.RecordingModeManager rmm =
                                            com.overdrive.app.daemon.CameraDaemon.getRecordingModeManager();
                                        if (rmm != null) {
                                            rmm.resyncFromHardware("sd-watchdog-remount-failed");
                                            logInfo("SD card watchdog: kicked RMM resyncFromHardware "
                                                + "to re-arm recording on internal fallback");
                                        }
                                    } catch (Throwable rt) {
                                        logWarn("SD card watchdog: RMM resync kick threw: "
                                            + rt.getMessage());
                                    }
                                }
                            }
                        } catch (Throwable t) {
                            logWarn("SD card watchdog: remount-failure setOutputDir push threw: "
                                + t.getMessage());
                        }
                        }  // end if (!sdFallbackRecoveryDone)

                        if (shouldLog) {
                            logError("SD card watchdog: remount FAILED - surveillance may use internal fallback");
                        }
                    }
                    } // end if (!sdHandled) — FIX audit R8 LOW
                } else if (watchSd && !sdRemounting) {
                    publishSdMountedLease();
                    // Card is healthy — reset failure counter (was a single
                    // transient probe failure, not a real unmount).
                    if (sdWatchdogConsecutiveFailures > 0) {
                        if (sdWatchdogConsecutiveFailures >= 2) {
                            logInfo("SD card watchdog: card is mounted again");
                        }
                        sdWatchdogConsecutiveFailures = 0;
                    }
                }

                // USB watchdog branch — independent state machine but shares
                // the schedule. Per user spec: USB-only configs must also fall
                // back to internal transparently when the stick disappears
                // mid-recording, but ALSO get a remount attempt when the
                // bus settles. Without this branch a USB-only surveillance
                // config that loses its drive stays on internal forever.
                // FIX (audit R5): mirror SD branch — use cheap fork-free
                // probe (StatFs+canWrite) so the per-minute tick never forks
                // a shell, AND apply two-strikes (single negative reading is
                // a transient probe failure, not real unmount). Eliminates the
                // false-positive remount cascade after every UI settings save.
                // FIX (audit R8, LOW): mirror SD-side fix — never `return;`
                // out of the whole tick on a first-strike USB probe
                // failure. The SD branch above is also independent and
                // its state must not be skipped if/when USB transient
                // failures stack at the start of a tick.
                boolean usbHandled = false;
                boolean usbRemounting = "USB".equals(writeFaultRemountClass);
                if (watchUsb && !usbRemounting && !isUsbLikelyMounted()) {
                    usbWatchdogConsecutiveFailures++;

                    // First failure: silent, just record and let the rest
                    // of the tick run. (FIX audit R8 LOW: was `return;`)
                    if (usbWatchdogConsecutiveFailures < 2) {
                        logDebug("USB watchdog: first-strike probe failure, deferring to next tick");
                        usbHandled = true;
                    }
                    if (!usbHandled) {

                    boolean shouldLogUsb = usbWatchdogConsecutiveFailures <= SD_WATCHDOG_MAX_VERBOSE_FAILURES ||
                                           usbWatchdogConsecutiveFailures % SD_WATCHDOG_QUIET_LOG_INTERVAL == 0;
                    if (shouldLogUsb) {
                        logWarn("USB watchdog: drive unmounted, attempting remount... (attempt #" +
                            usbWatchdogConsecutiveFailures + ")");
                    }
                    if (ensureUsbMounted(true)) {
                        logInfo("USB watchdog: remounted successfully after " +
                            usbWatchdogConsecutiveFailures + " attempts");
                        usbWatchdogConsecutiveFailures = 0;
                        // Re-arm the one-time internal-fallback recovery (see SD
                        // branch): drive is back, so a later drop recovers again.
                        usbFallbackRecoveryDone = false;
                        initUsbDirectories();
                        updateActiveDirectories();
                        try {
                            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                                com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
                            if (pipeline != null && pipeline.getSentry() != null
                                    && surveillanceStorageType == StorageType.USB) {
                                // FIX: use getLiveSurveillanceDir() — NOT getSurveillanceDir().
                                // getSurveillanceDir() returns the frozen field that
                                // updateActiveDirectories() SKIPS while surveillanceActive
                                // is true (an armed session). During a parked surveillance
                                // session the field stays at internal-fallback from when the
                                // USB dropped, so pushing it after remount success re-pins
                                // sentry to INTERNAL despite the USB being back. This was
                                // the root cause of "surveillance videos saved to internal
                                // for 10-15 min" — the SD watchdog branch (line ~7097)
                                // already has this fix; the USB branch was missed.
                                File liveSurvDir = getLiveSurveillanceDir();
                                pipeline.getSentry().setEventOutputDir(liveSurvDir);
                                logInfo("USB watchdog: updated sentry output dir to " +
                                    liveSurvDir.getAbsolutePath());
                            }

                            // Pano recorder dir re-poke: same rationale as
                            // the SD branch — gated to USB-backed recordings
                            // since otherwise the recordings dir didn't move.
                            if (pipeline != null && pipeline.getRecorder() != null
                                    && recordingsStorageType == StorageType.USB) {
                                // FIX (audit R5, LOW): use canonical USB path
                                // directly — see SD branch comment for rationale.
                                ResolvedDir rUsb = resolveActive(StorageType.USB,
                                    internalRecordingsDir, sdCardRecordingsDir, usbRecordingsDir,
                                    "recordings");
                                java.io.File newRecordingsDir = (usbRecordingsDir != null)
                                    ? usbRecordingsDir : rUsb.dir;
                                // FIX (audit R2): same writerAborted belt-and-
                                // suspenders as the SD branch — see comment
                                // there for full rationale.
                                try {
                                    com.overdrive.app.surveillance.HardwareEventRecorderGpu enc =
                                        pipeline.getRecorder().getEncoder();
                                    if (enc != null && enc.isWriterAborted()
                                            && pipeline.getRecorder().isRecording()) {
                                        logWarn("USB watchdog: encoder writer aborted "
                                            + "but wrapper.recording still true — forcing pipeline.stopRecording()"
                                            + " before setOutputDir to unblock RMM wedge recovery");
                                        // FIX (audit R7, HIGH): pipeline.stopRecording()
                                        // not recorder.stopRecording(); see
                                        // setRecordingsStorageType for rationale.
                                        pipeline.stopRecording();
                                    }
                                } catch (Throwable t) {
                                    logWarn("USB watchdog: writer-abort stop probe failed: "
                                        + t.getMessage());
                                }
                                pipeline.getRecorder().setOutputDir(newRecordingsDir);
                                logInfo("USB watchdog: pano recorder output dir updated to " +
                                    newRecordingsDir.getAbsolutePath()
                                    + " (in-flight segment may be lost; future segments use new path)");

                                // FIX (audit R7, HIGH): kick RMM resync to re-arm
                                // recording immediately on the freshly-remounted
                                // USB volume. Mirrors SD watchdog success branch.
                                try {
                                    com.overdrive.app.recording.RecordingModeManager rmm =
                                        com.overdrive.app.daemon.CameraDaemon.getRecordingModeManager();
                                    if (rmm != null) {
                                        rmm.resyncFromHardware("usb-watchdog-remount-success");
                                        logInfo("USB watchdog: kicked RMM resyncFromHardware "
                                            + "to re-arm recording on remounted volume");
                                    }
                                } catch (Throwable rt) {
                                    logWarn("USB watchdog: RMM resync kick threw: "
                                        + rt.getMessage());
                                }
                            }
                        } catch (Throwable t) {
                            logWarn("USB watchdog: could not update recorder/sentry dir: " + t.getMessage());
                        }

                        // Same RecordingsIndex re-arm + reconcile pattern as
                        // the SD watchdog branch — see comment there. Hot-
                        // mounted USB sticks otherwise stay invisible to the
                        // index until the 1-hour periodic reconcile.
                        notifyRecordingsIndexOfStorageChange("USB watchdog");
                    } else {
                        // FIX (audit R4): symmetric to SD branch — eagerly fall
                        // back active dirs to internal on USB remount failure
                        // so cleanup / recordings-stats / pre-flight reserve
                        // callers see truthful paths immediately.
                        try {
                            discoverVolumes();
                            updateActiveDirectories();
                            logWarn("USB watchdog: remount FAILED — fell back active dirs to internal "
                                + "(recordings=" + getRecordingsDir().getAbsolutePath() + ")");
                        } catch (Throwable t) {
                            logWarn("USB watchdog: remount-failure fallback re-resolve threw: "
                                + t.getMessage());
                        }

                        // FIX (audit R5, HIGH): identical recovery to SD
                        // FAILURE branch — see comment there. Without this,
                        // a USB-only configuration that loses the stick mid-
                        // segment continues to write to the vanished mount
                        // until ACC OFF/ON or daemon restart.
                        //
                        // IDEMPOTENCY: one-time transition action, latched on
                        // usbFallbackRecoveryDone — see the SD branch + the field
                        // doc for why re-running this every 15s zeroes out
                        // continuous recording. Reset on a successful remount.
                        if (usbFallbackRecoveryDone) {
                            logDebug("USB watchdog: internal-fallback recovery already applied "
                                + "this outage — skipping recorder re-push (idempotent)");
                        } else {
                        try {
                            com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                                com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
                            if (pipeline != null && pipeline.getRecorder() != null
                                    && recordingsStorageType == StorageType.USB) {
                                try {
                                    com.overdrive.app.surveillance.HardwareEventRecorderGpu enc =
                                        pipeline.getRecorder().getEncoder();
                                    if (enc != null && enc.isWriterAborted()
                                            && pipeline.getRecorder().isRecording()) {
                                        logWarn("USB watchdog: remount FAILED + encoder writer aborted "
                                            + "— forcing pipeline.stopRecording before internal-fallback setOutputDir "
                                            + "to unblock RMM wedge recovery");
                                        // FIX (audit R7, HIGH): pipeline.stopRecording()
                                        // not recorder.stopRecording(); see
                                        // setRecordingsStorageType for rationale.
                                        pipeline.stopRecording();
                                    } else if (pipeline.getRecorder().isRecording()
                                            && isInternalRecordingPath(enc == null ? null : enc.getCurrentOutputPath())) {
                                        // A write fault already moved this recording to internal storage.
                                        logInfo("USB watchdog: remount FAILED, but the recording is already on "
                                            + "internal storage; it keeps going");
                                    } else if (pipeline.getRecorder().isRecording()) {
                                        logWarn("USB watchdog: remount FAILED while recording — "
                                            + "forcing pipeline.stopRecording so internal-fallback setOutputDir "
                                            + "applies on next start (in-flight segment lost)");
                                        // FIX (audit R7, HIGH): pipeline.stopRecording()
                                        // not recorder.stopRecording(); see
                                        // setRecordingsStorageType for rationale.
                                        pipeline.stopRecording();
                                    }
                                } catch (Throwable t) {
                                    logWarn("USB watchdog: remount-failure stop probe threw: "
                                        + t.getMessage());
                                }
                                ResolvedDir rFallback = resolveActive(StorageType.INTERNAL,
                                    internalRecordingsDir, sdCardRecordingsDir, usbRecordingsDir,
                                    "recordings");
                                java.io.File internalFallbackDir = rFallback.dir;
                                if (internalFallbackDir != null) {
                                    pipeline.getRecorder().setOutputDir(internalFallbackDir);
                                    usbFallbackRecoveryDone = true;
                                    logWarn("USB watchdog: remount FAILED — pushed pano recorder dir "
                                        + "to INTERNAL fallback " + internalFallbackDir.getAbsolutePath()
                                        + " (future segments land on internal until USB recovers; "
                                        + "recovery latched — won't re-disrupt recording on later failed ticks)");

                                    // FIX (audit R7, HIGH): kick RMM resync to
                                    // re-arm recording on the internal fallback
                                    // immediately, mirroring SD failure branch.
                                    try {
                                        com.overdrive.app.recording.RecordingModeManager rmm =
                                            com.overdrive.app.daemon.CameraDaemon.getRecordingModeManager();
                                        if (rmm != null) {
                                            rmm.resyncFromHardware("usb-watchdog-remount-failed");
                                            logInfo("USB watchdog: kicked RMM resyncFromHardware "
                                                + "to re-arm recording on internal fallback");
                                        }
                                    } catch (Throwable rt) {
                                        logWarn("USB watchdog: RMM resync kick threw: "
                                            + rt.getMessage());
                                    }
                                }
                            }
                        } catch (Throwable t) {
                            logWarn("USB watchdog: remount-failure setOutputDir push threw: "
                                + t.getMessage());
                        }
                        }  // end if (!usbFallbackRecoveryDone)

                        if (shouldLogUsb) {
                            logError("USB watchdog: remount FAILED - surveillance may use internal fallback");
                        }
                    }
                    } // end if (!usbHandled) — FIX audit R8 LOW
                } else if (watchUsb && !usbRemounting) {
                    // FIX (audit R5): mirror SD reset path — only log "mounted
                    // again" when we actually crossed the two-strikes threshold,
                    // otherwise the tick is a single transient probe failure
                    // recovering on the very next read (not user-visible).
                    if (usbWatchdogConsecutiveFailures > 0) {
                        if (usbWatchdogConsecutiveFailures >= 2) {
                            logInfo("USB watchdog: drive is mounted again");
                        }
                        usbWatchdogConsecutiveFailures = 0;
                    }
                }
            } catch (Exception e) {
                logWarn("Volume watchdog error: " + e.getMessage());
            }
        }, SD_WATCHDOG_INTERVAL_SECONDS, SD_WATCHDOG_INTERVAL_SECONDS, TimeUnit.SECONDS);

        logInfo("Started volume mount watchdog (interval=" + SD_WATCHDOG_INTERVAL_SECONDS +
            "s, sd=" + watchSd + ", usb=" + watchUsb + ")");
    }

    /**
     * Stop SD card mount watchdog (call when exiting sentry mode or ACC comes back on).
     */
    public void stopSdCardWatchdog() {
        if (sdCardWatchdog != null) {
            sdCardWatchdog.shutdown();
            try {
                if (!sdCardWatchdog.awaitTermination(3, TimeUnit.SECONDS)) {
                    sdCardWatchdog.shutdownNow();
                }
            } catch (InterruptedException e) {
                sdCardWatchdog.shutdownNow();
            }
            sdCardWatchdog = null;
            logInfo("Stopped SD card mount watchdog");
        }
    }
    
    /**
     * Set recording active state. Periodic cleanup runs continuously regardless
     * (started at daemon boot via {@link #startPeriodicCleanup()}); this flag
     * is kept for callers that may consult {@link #isRecordingActive()}.
     */
    public void setRecordingActive(boolean active) {
        recordingActive.set(active);
    }

    /**
     * Wires the authoritative "encoder is currently writing" probe used by
     * the cleanup gate. Should point at HardwareEventRecorderGpu.isWritingToFile.
     * Pipeline init wires this once; release-and-reinit cycles can re-wire.
     * Passing null reverts to the default (always false → cleanup never blocked).
     */
    public void setEncoderWritingProbe(java.util.function.BooleanSupplier probe) {
        this.encoderWritingProbe = probe != null ? probe : () -> false;
        if (probe != null) {
            probeWired.set(true);
        }
    }

    /**
     * True when the encoder is actively writing packets to disk. The cleanup
     * paths (post-save, periodic, sidecar) consult this before running
     * destructive deletes; if true, the cleanup is deferred to the deferred
     * queue and drained on the next non-recording pass.
     *
     * Cheap (volatile read) — safe to call from any thread, every iteration.
     */
    private boolean isEncoderWriting() {
        try {
            return encoderWritingProbe.getAsBoolean();
        } catch (Exception e) {
            // A buggy probe must never block cleanup forever — fail open on
            // recoverable exceptions. Errors (OOM, StackOverflow, LinkageError)
            // propagate; "treat the JVM as healthy and run a delete burst" is
            // the wrong default response to a process that's already broken.
            return false;
        }
    }

    /**
     * Set surveillance active state. See {@link #setRecordingActive(boolean)}
     * for periodic-cleanup lifetime semantics.
     */
    public void setSurveillanceActive(boolean active) {
        surveillanceActive.set(active);
    }

    /**
     * Mark the telemetry file of the trip being recorded, or pass {@code null}
     * on stop. Path-based rather than a boolean so older trip files can still
     * be reaped during an active trip.
     */
    public void setActiveTripFile(File file) {
        activeTripFilePath = (file != null) ? file.getAbsolutePath() : null;
    }

    /**
     * Move the active trip file while holding {@link #tripsCleanupLock}, so cleanup
     * cannot observe a marker/file mismatch. Restore the source marker on failure.
     * The journal starts in internal storage ({@link #getTripJournalDir()}); the
     * finalized file may require a cross-volume copy and delete.
     */
    public boolean moveActiveTripFile(File from, File to) {
        synchronized (tripsCleanupLock) {
            setActiveTripFile(to);
            boolean moved = false;
            try {
                moved = moveFileCrossVolume(from, to);
            } finally {
                if (!moved) {
                    setActiveTripFile(from);
                }
            }
            return moved;
        }
    }

    /**
     * Move a file, preferring an atomic {@code renameTo} and falling back to
     * copy+delete across filesystems. Returns true only when {@code to} holds
     * the complete content; on a failed copy the destination is removed and
     * the source left intact, so the caller never loses the only copy.
     */
    public static boolean moveFileCrossVolume(File from, File to) {
        if (from == null || to == null) return false;
        if (from.getAbsolutePath().equals(to.getAbsolutePath())) return true;
        try {
            File parent = to.getParentFile();
            if (parent != null && !RemovableStorageFs.isDirectory(parent)) RemovableStorageFs.mkdirs(parent);
        } catch (Throwable ignored) {}
        try {
            if (RemovableStorageFs.renameTo(from, to)) return true;
        } catch (Throwable ignored) {}
        try {
            if (RemovableStorageFs.isRouted(from) || RemovableStorageFs.isRouted(to)) {
                RemovableStorageFs.copy(from, to);
            } else {
                java.nio.file.Files.copy(from.toPath(), to.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            if (RemovableStorageFs.length(to) != RemovableStorageFs.length(from)) {
                try { RemovableStorageFs.delete(to); } catch (Throwable ignored) {}
                return false;
            }
            if (!RemovableStorageFs.delete(from)) {
                // Destination is complete; a lingering source is only an
                // orphan for the journal janitor to reap.
                logWarn("moveFileCrossVolume: copied but could not delete source "
                        + from.getAbsolutePath());
            }
            return true;
        } catch (Throwable e) {
            logWarn("moveFileCrossVolume failed " + from.getAbsolutePath() + " -> "
                    + to.getAbsolutePath() + ": " + e.getMessage());
            try { if (RemovableStorageFs.exists(to) && RemovableStorageFs.exists(from)) RemovableStorageFs.delete(to); } catch (Throwable ignored) {}
            return false;
        }
    }

    /**
     * Directory for the telemetry journal of the trip CURRENTLY being
     * recorded. Deliberately on internal storage ({@code /data/local/tmp},
     * the same durable location as the trip H2 database) rather than the
     * user-selected trips volume: the journal is the only recovery source
     * for an in-flight trip, and the field incident (log_DG87KWQX) showed
     * the SD card stalling and even dropping off the bus mid-drive. A
     * finalized trip's file is moved to {@link #getTripsDir()} by the
     * trip-end flow (see {@link #moveActiveTripFile}). Returns null when the
     * directory cannot be created (callers fall back to the trips dir).
     */
    public File getTripJournalDir() {
        File dir = new File(TRIP_JOURNAL_DIR);
        try {
            if (RemovableStorageFs.isDirectory(dir) || RemovableStorageFs.mkdirs(dir)) return dir;
        } catch (Throwable ignored) {}
        return null;
    }

    private static final String TRIP_JOURNAL_DIR = com.overdrive.app.util.ScratchRoot.path("overdrive_trip_journal");

    /**
     * Absolute path of the telemetry file for the trip CURRENTLY being recorded,
     * or null if no trip is active. Used by trip recovery to skip the in-flight
     * file — its DB row (inserted at trip START) is still half-open, so
     * recovery must neither finalize nor duplicate it mid-drive. Mirrors the
     * reaper's protectedTripPath.
     */
    public String getActiveTripFilePath() {
        return activeTripFilePath;
    }

    /**
     * Check if recording is active.
     */
    public boolean isRecordingActive() {
        return recordingActive.get();
    }
    
    /**
     * Check if surveillance is active.
     */
    public boolean isSurveillanceActive() {
        return surveillanceActive.get();
    }
    
    /**
     * Wipes every media file (and JSON sidecars) for the given category from
     * all known storage locations — active dir, internal fallback, and SD-card
     * mirror — plus thumbnails for that category.
     *
     * Used by the user-initiated "Reset Data" feature. Holds the per-category
     * cleanup lock for {@code category} so it cannot race with periodic cleanup
     * or any in-flight delete in that category.
     *
     * @param category one of "recordings", "surveillance", "proximity", "trips"
     * @return number of files deleted, or -1 on unknown category
     */
    public long wipeMediaCategory(String category) {
        if (category == null) return -1;
        List<File> dirs;
        switch (category) {
            case "recordings":  dirs = getAllRecordingsDirs(); break;
            case "surveillance": dirs = getAllSurveillanceDirs(); break;
            case "proximity":   dirs = getAllProximityDirs(); break;
            case "trips":       dirs = getAllTripsDirs(); break;
            default: return -1;
        }
        final String wipePrefix = namePrefixForCategory(category);
        // Anchor prefixes this wipe owns. Two deltas from the RETENTION aux set:
        // proximity_ is excluded (the UI offers "reset proximity" separately, so a
        // recordings reset must not consume those clips), and per-actor thumbs are
        // added as COMPOSED prefixes (thumb_ + each owned anchor prefix) because they
        // are written next to their segment. Composed rather than a bare "thumb_" so a
        // thumb_event_* that landed in a shared dir stays surveillance's to delete.
        final String[] wipeAuxPrefixes;
        switch (category) {
            case "recordings":
                wipeAuxPrefixes = new String[]{
                    "dvr_", "replay_", "thumb_cam", "thumb_dvr_", "thumb_replay_"};
                break;
            case "surveillance":
                // Composed, not the retention set's bare "thumb_": that would also
                // match thumb_cam_*/thumb_dvr_* if a shared dir holds both.
                wipeAuxPrefixes = new String[]{"thumb_event_"};
                break;
            default:
                wipeAuxPrefixes = auxiliaryPrefixesForCategory(category);
        }

        // FIX (audit R4): protect the in-flight encoder output and any *.tmp
        // newer than the 10-min grace window used by sweepOrphanTempFiles.
        // Without these gates, a user-initiated Reset Data → Recordings during
        // an active CONTINUOUS / DRIVE_MODE pano session unlinks the open
        // *.mp4.tmp the encoder is currently writing into; recovery only
        // happens after RMM wedge detection (~30-60 s).
        //
        // Probe the encoder's active path through the live pipeline. We look
        // up GpuSurveillancePipeline lazily so the wipe still works when no
        // recorder exists (e.g., daemon shutdown). For the trips category we
        // also honour activeTripFilePath like sweepOrphanTempFiles does.
        String activeEncoderPath = null;
        String activeEncoderTmpPath = null;
        if ("recordings".equals(category) || "surveillance".equals(category)
                || "proximity".equals(category)) {
            try {
                com.overdrive.app.surveillance.GpuSurveillancePipeline pipeline =
                    com.overdrive.app.daemon.CameraDaemon.getGpuPipeline();
                if (pipeline != null && pipeline.getRecorder() != null) {
                    com.overdrive.app.surveillance.HardwareEventRecorderGpu enc =
                        pipeline.getRecorder().getEncoder();
                    if (enc != null) {
                        // Force a clean segment finalise so the encoder is no
                        // longer holding an open fd against any path we are
                        // about to nuke. Best-effort — if it throws or the
                        // recorder isn't actually recording the call is a
                        // no-op.
                        try {
                            if (pipeline.getRecorder().isRecording()) {
                                logWarn("wipeMediaCategory(" + category + "): recording active, "
                                    + "forcing pipeline.stopRecording before wipe to finalise current segment");
                                // FIX (audit R7, HIGH): pipeline.stopRecording()
                                // not recorder.stopRecording(); recorder-only
                                // stop leaves pipeline.currentMode pinned at
                                // NORMAL_RECORDING and RMM rejects re-activation,
                                // wedging recording until ACC OFF/ON. See
                                // setRecordingsStorageType for full rationale.
                                pipeline.stopRecording();
                                // Kick RMM so re-activation runs immediately on
                                // the next ticker rather than after up-to-30s.
                                try {
                                    com.overdrive.app.recording.RecordingModeManager rmm =
                                        com.overdrive.app.daemon.CameraDaemon.getRecordingModeManager();
                                    if (rmm != null) {
                                        rmm.resyncFromHardware("wipe-media-" + category);
                                    }
                                } catch (Throwable rt) {
                                    logWarn("wipeMediaCategory: RMM resync kick threw: "
                                        + rt.getMessage());
                                }
                            }
                        } catch (Throwable t) {
                            logWarn("wipeMediaCategory: stopRecording before wipe threw: "
                                + t.getMessage());
                        }
                        activeEncoderPath = enc.getCurrentOutputPath();
                        if (activeEncoderPath != null) {
                            activeEncoderTmpPath = activeEncoderPath + ".tmp";
                        }
                    }
                }
            } catch (Throwable t) {
                logWarn("wipeMediaCategory: encoder-path probe threw: " + t.getMessage());
            }
        }
        final String protEncoderPath = activeEncoderPath;
        final String protEncoderTmpPath = activeEncoderTmpPath;
        final long tmpGraceCutoff = System.currentTimeMillis() - (10L * 60L * 1000L);

        long deleted = 0;
        long skippedActive = 0;
        synchronized (lockForCategory(category)) {
            for (File dir : dirs) {
                if (dir == null || !RemovableStorageFs.exists(dir) || !RemovableStorageFs.isDirectory(dir)) continue;
                File[] files = RemovableStorageFs.listFiles(dir);
                if (files == null) {
                    // FUSE-bridged SD/USB returns null under daemon UID 2000. Without
                    // this fallback a user "delete all" on an SD-configured category
                    // silently deletes ZERO files while reporting success — the SD
                    // bytes remain. Mirror getDirectoriesTotalSize's shell-ls fallback.
                    files = listFilesViaShell(dir);
                }
                if (files == null) continue;
                for (File f : files) {
                    if (RemovableStorageFs.isFile(f)) {
                        String name = f.getName();
                        String absPath = f.getAbsolutePath();
                        // Category gate. The dir list can contain roots shared with
                        // other categories — the flat legacy base, and (for
                        // recordings) the proximity dirs — so an ungated wipe would
                        // delete a sibling category's clips. Anchors, sidecars and
                        // .tmp partials all carry the anchor's prefix, so one
                        // prefix test covers every shape. Null prefix (trips) keeps
                        // the old wipe-everything behaviour for its dedicated dirs.
                        if (wipePrefix != null
                                && !nameMatchesCategoryPrefix(name, wipePrefix, wipeAuxPrefixes)) {
                            continue;
                        }
                        // Skip the encoder's currently-open output path and
                        // its .tmp companion.
                        if (protEncoderPath != null
                                && (absPath.equals(protEncoderPath)
                                    || absPath.equals(protEncoderTmpPath))) {
                            skippedActive++;
                            continue;
                        }
                        // Skip in-flight trip file (mirrors sweepOrphanTempFiles).
                        if ("trips".equals(category)
                                && isProtectedTripFile(f)) {
                            skippedActive++;
                            continue;
                        }
                        // Honour the same 10-min grace window for any *.tmp
                        // partial — newer than that and a writer may still
                        // hold it open.
                        if (name.endsWith(".tmp") && RemovableStorageFs.lastModified(f) > tmpGraceCutoff) {
                            skippedActive++;
                            continue;
                        }
                        boolean wiped = RemovableStorageFs.delete(f);
                        if (!wiped) wiped = deleteFileViaShell(f);
                        if (wiped) {
                            deleted++;
                            // Drop the H2 row eagerly so the next
                            // /api/recordings call doesn't return a phantom
                            // entry for a just-wiped file. Mirrors the
                            // single-file deleteRecording path.
                            if (name.endsWith(".mp4")) {
                                try {
                                    com.overdrive.app.server.RecordingsIndex
                                            .getInstance().removeByPath(f.getAbsolutePath());
                                } catch (Throwable ignored) {
                                    // Index not initialised in this
                                    // process; reconcile() will catch up.
                                }
                            }
                        }
                    }
                }
            }

            // Best-effort thumbnail cleanup. Thumbnails live alongside the
            // active dir's parent in a "thumbs" subfolder; nuking the whole
            // dir would also kill any other category's thumbs, so we limit
            // to those derived from the just-wiped filenames. Cheaper to
            // just blow away the whole thumbs dir on a media wipe.
            try {
                File baseDir = (dirs.isEmpty() || dirs.get(0).getParentFile() == null)
                    ? null : dirs.get(0).getParentFile();
                if (baseDir != null) {
                    File thumbs = new File(baseDir, "thumbs");
                    if (RemovableStorageFs.exists(thumbs) && RemovableStorageFs.isDirectory(thumbs)) {
                        File[] thumbFiles = RemovableStorageFs.listFiles(thumbs);
                        if (thumbFiles == null) {
                            // FUSE-bridged SD/USB returns null here too. The thumbs
                            // cache is reaped by nothing else (it isn't scoped by any
                            // category limit), so without the shell-ls fallback an
                            // external "delete all" leaves every cached JPEG on the
                            // card. Mirror the main wipe loop above.
                            thumbFiles = listFilesViaShell(thumbs);
                        }
                        if (thumbFiles != null) {
                            for (File t : thumbFiles) {
                                if (RemovableStorageFs.isFile(t) && !RemovableStorageFs.delete(t)) deleteFileViaShell(t);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        // The reporting size/count cache is now served stale-while-revalidate,
        // so without this a user-initiated "Reset Data" (which deletes the ENTIRE
        // category) leaves the storage card reporting the full pre-wipe figure
        // for the rest of the TTL and one further poll. Every other mutation path
        // (clip finalize, reap) already invalidates; this one never did, and it
        // is the most visibly wrong case since the user explicitly asked for the
        // data to be gone.
        if (deleted > 0) invalidateCategorySizeCache(category);

        logInfo("wipeMediaCategory(" + category + ") deleted " + deleted + " files"
            + (skippedActive > 0 ? " (skipped " + skippedActive
                + " in-flight/grace-window files)" : ""));
        return deleted;
    }

    /**
     * Shutdown all background threads.
     * Call this when the app is terminating.
     */
    public void shutdown() {
        surveillanceFallbackWorker.shutdownNow();
        pendingSurveillanceFallbacks.clear();
        publishedSurveillanceFallbacks.clear();
        retainedSurveillanceSources.clear();
        stopPeriodicCleanup();
        stopSdCardWatchdog();
        
        asyncCleanupExecutor.shutdown();
        try {
            if (!asyncCleanupExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                asyncCleanupExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            asyncCleanupExecutor.shutdownNow();
        }
        // Best-effort indexing: an interrupted scan is retried by the next start's catch-up.
        mediaScanExecutor.shutdownNow();
        
        logInfo("StorageManager shutdown complete");
    }
}
