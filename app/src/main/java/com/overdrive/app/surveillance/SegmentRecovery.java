package com.overdrive.app.surveillance;

import com.overdrive.app.storage.removable.RemovableStorageFs;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import com.overdrive.app.logging.DaemonLogger;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import com.overdrive.app.storage.removable.SeekableFileReader;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Rebuilds an interrupted {@code .mp4.tmp} from its {@link SegmentJournal}: the samples
 * {@link SegmentJournalWalk} matches in the mdat are re-muxed into a normal MP4, with the
 * audio track when enough of it matched, otherwise video-only.
 */
public final class SegmentRecovery {

    private static final DaemonLogger logger = DaemonLogger.getInstance("SegmentRecovery");

    /** A journal written this recently may still belong to a live writer (it flushes every second). */
    private static final long MIN_JOURNAL_AGE_MS = 5_000L;
    /** Outside the startup passes, an unattempted orphan this young still waits for a restart. */
    private static final long PENDING_WINDOW_MS = 60L * 60 * 1000;
    /** Recovery reads and rewrites on the recording card; yield after each chunk. */
    private static final long THROTTLE_BYTES = 1024L * 1024;
    private static final long THROTTLE_SLEEP_MS = 150L;
    private static final long MAX_TMP_BYTES = 4L * 1024 * 1024 * 1024;

    private static final Set<String> attempted =
            Collections.synchronizedSet(new HashSet<String>());
    private static final Set<String> inProgress =
            Collections.synchronizedSet(new HashSet<String>());
    private static volatile boolean startupPassesRunning = false;

    private SegmentRecovery() {
    }

    /** Held from before the first startup pass until the last one ends; sweeps keep every journaled orphan meanwhile. */
    public static void beginStartupPasses() {
        startupPassesRunning = true;
    }

    public static void endStartupPasses() {
        startupPassesRunning = false;
    }

    /** True while an orphaned {@code .mp4.tmp} still awaits (or is undergoing) its recovery attempt. */
    public static boolean isPending(File tmp) {
        if (tmp == null || !tmp.getName().endsWith(".mp4.tmp")) return false;
        String path = tmp.getAbsolutePath();
        if (inProgress.contains(path)) return true;
        if (attempted.contains(path)) return false;
        File jnl = SegmentJournal.fileFor(tmp);
        if (!RemovableStorageFs.isFile(jnl)) return false;
        if (startupPassesRunning) return true;
        long age = System.currentTimeMillis() - RemovableStorageFs.lastModified(jnl);
        return age >= 0 && age < PENDING_WINDOW_MS;
    }

    /** Recovers every orphaned journaled segment in {@code dir}; returns the count recovered. */
    public static int recoverOrphans(File dir) {
        if (dir == null || !RemovableStorageFs.isDirectory(dir)) return 0;
        File[] tmps = RemovableStorageFs.listFiles(dir, (d, name) -> name.endsWith(".mp4.tmp"));
        if (tmps == null) {
            try {
                tmps = com.overdrive.app.storage.StorageManager.getInstance()
                        .listFilesWithFallback(dir, ".mp4.tmp");
            } catch (Throwable t) {
                return 0;
            }
        }
        if (tmps == null) return 0;
        int recovered = 0;
        for (File tmp : tmps) {
            File jnl = SegmentJournal.fileFor(tmp);
            String path = tmp.getAbsolutePath();
            if (!RemovableStorageFs.isFile(jnl) || attempted.contains(path) || inProgress.contains(path)) continue;
            if (SegmentJournal.isActive(jnl)) continue;
            long age = System.currentTimeMillis() - RemovableStorageFs.lastModified(jnl);
            if (age >= 0 && age < MIN_JOURNAL_AGE_MS) continue;  // negative = clock reset: old
            inProgress.add(path);
            try {
                File out = recover(tmp, jnl);
                if (out != null) {
                    recovered++;
                    try {
                        com.overdrive.app.storage.StorageManager.getInstance().onFileSaved(out);
                    } catch (Throwable ignored) {
                    }
                    try {
                        com.overdrive.app.server.RecordingsIndex.getInstance().upsert(out);
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable t) {
                logger.warn("Recovery failed for " + tmp.getName() + ": " + t.getMessage());
            } finally {
                attempted.add(path);
                inProgress.remove(path);
            }
        }
        return recovered;
    }

    /** @return the recovered clip, or null when nothing usable could be rebuilt. */
    static File recover(File tmp, File jnl) throws IOException {
        SegmentJournalWalk.Journal j;
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(RemovableStorageFs.openInput(jnl), 64 * 1024))) {
            j = SegmentJournalWalk.read(in);
        }
        if (j == null) {
            logger.warn("Recovery skipped (unreadable journal): " + tmp.getName());
            return null;
        }
        long len = RemovableStorageFs.length(tmp);
        if (len <= 0 || len > MAX_TMP_BYTES) return null;
        SegmentJournalWalk.Walk w;
        try (SeekableFileReader raf = new SeekableFileReader(tmp)) {
            SegmentJournalWalk.Source src = new SegmentJournalWalk.Source() {
                @Override
                public long length() {
                    return len;
                }

                @Override
                public void readFully(long pos, byte[] dst, int n) throws IOException {
                    raf.seek(pos);
                    raf.readFully(dst, 0, n);
                }
            };
            long payload = SegmentJournalWalk.findMdatPayload(src);
            if (payload < 0) return null;
            w = SegmentJournalWalk.walk(j, src, payload);
        }
        if (!SegmentJournalWalk.videoUsable(w)) {
            logger.warn("Recovery skipped (" + w.video.size() + " usable samples): " + tmp.getName());
            return null;
        }
        String videoOnlyReason = SegmentJournalWalk.audioVerdict(j, w);
        if (j.hasAudio()) {
            logger.info("Recovery walk of " + tmp.getName() + " stopped at byte " + w.stopOffset
                    + " (" + w.stopReason + ")");
        }
        String tmpPath = tmp.getAbsolutePath();
        File target = new File(tmpPath.substring(0, tmpPath.length() - ".tmp".length()));
        if (RemovableStorageFs.exists(target)) {
            String p = target.getAbsolutePath();
            target = new File(p.substring(0, p.length() - ".mp4".length()) + "_recovered.mp4");
            if (RemovableStorageFs.exists(target)) return null;
        }
        File staging = new File(target.getAbsolutePath() + ".recovering");
        boolean ok = false;
        try {
            try {
                remux(tmp, j, w, videoOnlyReason == null, staging);
            } catch (IOException | RuntimeException e) {
                // An interrupted recovery is not an audio failure: stop instead of a second full pass.
                if (videoOnlyReason != null || Thread.currentThread().isInterrupted()) throw e;
                logger.warn("Recovery with audio failed (" + e.getMessage() + "), retrying video-only: "
                        + tmp.getName());
                RemovableStorageFs.delete(staging);
                videoOnlyReason = "audio remux failed";
                remux(tmp, j, w, false, staging);
            }
            ok = RemovableStorageFs.renameTo(staging, target);
        } finally {
            if (!ok) RemovableStorageFs.delete(staging);
        }
        if (!ok) return null;
        RemovableStorageFs.delete(tmp);
        RemovableStorageFs.delete(jnl);
        long durMs = (w.video.get(w.video.size() - 1).ptsUs - w.video.get(0).ptsUs) / 1000L;
        String audio = !j.hasAudio() ? ""
                : videoOnlyReason == null ? ", audio " + w.audio.size() + " of " + j.audio.size() + " frames"
                : ", video only (" + videoOnlyReason + ")";
        logger.info("Recovered interrupted clip " + target.getName() + ": " + w.video.size()
                + " of " + j.video.size() + " journaled frames" + audio + ", " + durMs + " ms");
        return target;
    }

    private static void remux(File tmp, SegmentJournalWalk.Journal j, SegmentJournalWalk.Walk w,
            boolean withAudio, File staging) throws IOException {
        MediaFormat format = MediaFormat.createVideoFormat(j.mime, j.width, j.height);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(j.csd0));
        if (j.csd1 != null) format.setByteBuffer("csd-1", ByteBuffer.wrap(j.csd1));
        List<SegmentJournalWalk.Sample> video = w.video;
        List<SegmentJournalWalk.Sample> audio = withAudio
                ? w.audio : Collections.<SegmentJournalWalk.Sample>emptyList();
        int max = 0;
        for (SegmentJournalWalk.Sample s : video) max = Math.max(max, s.size);
        for (SegmentJournalWalk.Sample s : audio) max = Math.max(max, s.size);
        byte[] bytes = new byte[max];
        ByteBuffer buf = ByteBuffer.allocateDirect(max);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        MediaMuxer mux = RemovableStorageFs.newMuxer(new java.io.File(staging.getAbsolutePath()), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        try (SeekableFileReader raf = new SeekableFileReader(tmp)) {
            int videoTrack = mux.addTrack(format);
            int audioTrack = -1;
            if (withAudio) {
                // As the recorder adds it (HardwareEventRecorderGpu.maybeAddAudioTrack).
                MediaFormat af = MediaFormat.createAudioFormat(j.audioMime, j.sampleRate, j.channels);
                af.setInteger(MediaFormat.KEY_AAC_PROFILE, j.aacProfile);
                if (j.bitrate > 0) af.setInteger(MediaFormat.KEY_BIT_RATE, j.bitrate);
                af.setByteBuffer("csd-0", ByteBuffer.wrap(j.audioCsd0));
                audioTrack = mux.addTrack(af);
            }
            mux.start();
            long origin = video.get(0).ptsUs;
            long sinceYield = 0;
            int vi = 0;
            int ai = 0;
            while (vi < video.size() || ai < audio.size()) {
                boolean isVideo = ai >= audio.size()
                        || (vi < video.size() && video.get(vi).ptsUs <= audio.get(ai).ptsUs);
                SegmentJournalWalk.Sample s = isVideo ? video.get(vi++) : audio.get(ai++);
                raf.seek(s.offset);
                raf.readFully(bytes, 0, s.size);
                if (isVideo) toAnnexB(bytes, s.size);
                buf.clear();
                buf.put(bytes, 0, s.size);
                buf.flip();
                int flags = (s.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                info.set(0, s.size, s.ptsUs - origin, flags);
                mux.writeSampleData(isVideo ? videoTrack : audioTrack, buf, info);
                sinceYield += s.size;
                if (sinceYield >= THROTTLE_BYTES) {
                    sinceYield = 0;
                    try {
                        Thread.sleep(THROTTLE_SLEEP_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("recovery interrupted");
                    }
                }
            }
            mux.stop();
        } finally {
            try { mux.release(); } catch (Throwable ignored) {}
        }
    }

    /** Rewrites 4-byte NAL lengths as start codes in place (same byte count). */
    private static void toAnnexB(byte[] b, int size) {
        int p = 0;
        while (p + 4 <= size) {
            int nal = ((b[p] & 0xFF) << 24) | ((b[p + 1] & 0xFF) << 16)
                    | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
            b[p] = 0;
            b[p + 1] = 0;
            b[p + 2] = 0;
            b[p + 3] = 1;
            p += 4 + nal;
        }
    }
}
