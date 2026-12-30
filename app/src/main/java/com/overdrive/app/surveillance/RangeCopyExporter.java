package com.overdrive.app.surveillance;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import com.overdrive.app.safekeep.util.TokenBucket;
import com.overdrive.app.storage.removable.RemovableStorageFs;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * "Save as one video", grid layout: joins the recorded clips of a range back to back into one MP4
 * without decoding (stream copy). No codec, no GL, no camera work: only file reads and one muxer, so
 * it is fast and leaves the picture exactly as recorded (all four cameras). Each clip starts at its
 * first sync frame at or before its part of the range. Audio is copied when asked for and present;
 * clips without sound get silence so later audio stays in step with the picture. Card reads are paced
 * like SafeKeep's ({@link Pacer}) so the recorder keeps the card when an event or ACC ON needs it.
 */
public final class RangeCopyExporter {
    private static final int MIN_BUFFER_BYTES = 1 << 20;
    // Stop requests are checked every this many samples.
    private static final int STOP_CHECK_SAMPLES = 16;

    private RangeCopyExporter() {}

    /** Copies {@code items} (sorted by start, non-overlapping parts) into {@code output}. */
    public static DashcamViewExporter.Result run(List<DashcamViewExporter.Item> items, boolean withAudio,
                                                 File output, DashcamViewExporter.Listener listener,
                                                 BooleanSupplier recorderWriting)
            throws DashcamViewExporter.ExportException {
        if (items.isEmpty()) throw new DashcamViewExporter.ExportException("unavailable", "No clips in range");
        Formats f = probe(items, withAudio);
        long totalMs = 0;
        for (DashcamViewExporter.Item it : items) totalMs += Math.max(0L, it.toWall - it.fromWall);
        MediaMuxer muxer = null;
        boolean started = false;
        DashcamViewExporter.Result result = new DashcamViewExporter.Result();
        try {
            muxer = RemovableStorageFs.newMuxer(output, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int videoTrack = muxer.addTrack(f.video);
            int audioTrack = -1;
            if (f.audio != null) {
                try {
                    audioTrack = muxer.addTrack(f.audio);
                } catch (Throwable t) {
                    audioTrack = -1;
                }
            }
            muxer.start();
            started = true;
            AacGapFill gap = audioTrack >= 0
                    ? new AacGapFill(muxer, audioTrack, f.silence, f.sampleRate, -1L) : null;
            ByteBuffer buf = ByteBuffer.allocateDirect(MIN_BUFFER_BYTES);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            Splice splice = new Splice();
            Pacer pacer = new Pacer(recorderWriting, listener);
            long doneMs = 0;
            int n = 0;
            for (DashcamViewExporter.Item it : items) {
                MediaExtractor v = new MediaExtractor();
                MediaExtractor a = null;
                try {
                    RemovableStorageFs.setDataSource(v, it.file);
                    int vt = track(v, "video/");
                    if (vt < 0) continue;
                    v.selectTrack(vt);
                    byte[] csd = csdOf(v.getTrackFormat(vt));
                    v.seekTo(Math.max(0L, (it.fromWall - it.clipStartWall) * 1000L),
                            MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                    long endUs = (it.toWall - it.clipStartWall) * 1000L;
                    long t0 = v.getSampleTime();
                    if (t0 < 0 || t0 >= endUs) continue;
                    splice.beginClip(t0);
                    if (gap != null) {
                        a = new MediaExtractor();
                        RemovableStorageFs.setDataSource(a, it.file);
                        int at = track(a, "audio/");
                        if (at >= 0 && sameAudio(f.audio, a.getTrackFormat(at))) {
                            a.selectTrack(at);
                            a.seekTo(t0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                        } else {
                            a.release();
                            a = null;
                        }
                    }
                    // A clip whose encoder session had other parameter sets carries them in-band.
                    boolean inband = !Arrays.equals(csd, f.videoCsd);
                    boolean first = true;
                    while (true) {
                        long t = v.getSampleTime();
                        if (t < 0 || t >= endUs) break;
                        if (++n % STOP_CHECK_SAMPLES == 0) checkStop(listener);
                        buf = ensure(buf, (int) Math.max(v.getSampleSize(), 0L) + (inband ? csd.length : 0));
                        buf.clear();
                        int off = 0;
                        if (inband && first && csd.length > 0) {
                            buf.put(csd);
                            off = csd.length;
                        }
                        int size = v.readSampleData(buf, off);
                        if (size < 0) break;
                        pacer.take(size);
                        boolean key = (v.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0;
                        info.set(0, off + size, splice.video(t), key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                        muxer.writeSampleData(videoTrack, buf, info);
                        result.frames++;
                        first = false;
                        if (a != null) a = pumpAudio(a, t, muxer, audioTrack, gap, splice, buf, info, pacer);
                        if (listener != null && totalMs > 0) {
                            long clipMs = Math.max(0L, t - t0) / 1000L;
                            listener.onProgress((float) Math.min(1.0, (doneMs + clipMs) / (double) totalMs));
                        }
                        if (!v.advance()) break;
                    }
                    if (a != null) pumpAudio(a, splice.lastIn() + splice.frameUs(), muxer, audioTrack, gap, splice, buf, info, pacer);
                } finally {
                    v.release();
                    if (a != null) a.release();
                }
                splice.endClip();
                if (gap != null) gap.fillSilenceBefore(splice.cursor());
                doneMs += Math.max(0L, it.toWall - it.fromWall);
            }
            if (result.frames == 0) throw new DashcamViewExporter.ExportException("unavailable", "No frames were exported");
            result.width = f.width;
            result.height = f.height;
            result.audio = audioTrack >= 0;
            return result;
        } catch (DashcamViewExporter.ExportException e) {
            throw e;
        } catch (Throwable t) {
            throw new DashcamViewExporter.ExportException("failed", String.valueOf(t.getMessage()));
        } finally {
            if (muxer != null) {
                try {
                    if (started) muxer.stop();
                } catch (Throwable ignored) {
                }
                try {
                    muxer.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Audio samples of this clip up to {@code upToUs} (clip time); null once the clip's audio is done. */
    private static MediaExtractor pumpAudio(MediaExtractor a, long upToUs, MediaMuxer muxer, int track,
                                            AacGapFill gap, Splice splice, ByteBuffer buf,
                                            MediaCodec.BufferInfo info, Pacer pacer)
            throws DashcamViewExporter.ExportException {
        while (true) {
            long t = a.getSampleTime();
            if (t < 0) {
                a.release();
                return null;
            }
            if (t > upToUs) return a;
            if (t >= splice.clipStart()) {
                long pts = splice.map(t);
                if (pts > gap.lastPtsUs) {
                    gap.fillSilenceBefore(pts);
                    buf.clear();
                    int size = a.readSampleData(buf, 0);
                    if (size > 0) {
                        pacer.take(size);
                        info.set(0, size, pts, MediaCodec.BUFFER_FLAG_KEY_FRAME);
                        muxer.writeSampleData(track, buf, info);
                        gap.lastPtsUs = pts;
                    }
                }
            }
            if (!a.advance()) {
                a.release();
                return null;
            }
        }
    }

    private static void checkStop(DashcamViewExporter.Listener listener) throws DashcamViewExporter.ExportException {
        String r = listener != null ? listener.stopReason() : null;
        if (r != null) throw new DashcamViewExporter.ExportException(r, "Stopped: " + r, true);
    }

    /**
     * Card read pacing, as SafeKeep's uploads: 8 MB/s, 2 MB/s while the recorder writes. Waits are taken
     * in small steps (a bucket never holds a whole key frame) and end on a stop request.
     */
    static final class Pacer {
        static final int IDLE_RATE = 8 * 1024 * 1024;
        static final int BUSY_RATE = 2 * 1024 * 1024;
        private static final int STEP = 64 * 1024;
        private static final long RECHECK_MS = 1_000L;
        private final TokenBucket bucket = new TokenBucket(IDLE_RATE);
        private final BooleanSupplier writing;
        private final DashcamViewExporter.Listener listener;
        private long nextCheckMs;

        Pacer(BooleanSupplier writing, DashcamViewExporter.Listener listener) {
            this.writing = writing;
            this.listener = listener;
        }

        void take(int bytes) throws DashcamViewExporter.ExportException {
            long now = android.os.SystemClock.elapsedRealtime();
            if (now >= nextCheckMs) {
                nextCheckMs = now + RECHECK_MS;
                bucket.setRate(writing != null && writing.getAsBoolean() ? BUSY_RATE : IDLE_RATE);
            }
            try {
                for (int left = bytes; left > 0; left -= STEP) {
                    bucket.acquire(Math.min(left, STEP),
                            () -> listener != null && listener.stopReason() != null);
                    checkStop(listener);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DashcamViewExporter.ExportException("cancelled", "Cancelled", true);
            }
        }
    }

    private static ByteBuffer ensure(ByteBuffer buf, int need) {
        return need <= buf.capacity() ? buf : ByteBuffer.allocateDirect(Math.max(need, buf.capacity() * 2));
    }

    // ------------------------------------------------------------------ formats

    static final class Formats {
        MediaFormat video;
        byte[] videoCsd;
        MediaFormat audio;
        byte[] silence;
        int sampleRate;
        int width;
        int height;
    }

    /** Video format of the first clip (all must match its mime and size), audio of the first clip that has it. */
    private static Formats probe(List<DashcamViewExporter.Item> items, boolean withAudio)
            throws DashcamViewExporter.ExportException {
        Formats f = new Formats();
        for (DashcamViewExporter.Item it : items) {
            MediaExtractor ex = new MediaExtractor();
            try {
                RemovableStorageFs.setDataSource(ex, it.file);
                int vt = track(ex, "video/");
                if (vt < 0) continue;
                MediaFormat vf = ex.getTrackFormat(vt);
                int w = vf.getInteger(MediaFormat.KEY_WIDTH), h = vf.getInteger(MediaFormat.KEY_HEIGHT);
                if (f.video == null) {
                    f.video = vf;
                    f.videoCsd = csdOf(vf);
                    f.width = w;
                    f.height = h;
                } else if (w != f.width || h != f.height
                        || !String.valueOf(vf.getString(MediaFormat.KEY_MIME))
                        .equals(f.video.getString(MediaFormat.KEY_MIME))) {
                    throw new DashcamViewExporter.ExportException("unavailable",
                            "The range mixes recordings of different sizes.");
                }
                int at = withAudio && f.audio == null ? track(ex, "audio/") : -1;
                if (at >= 0) {
                    f.audio = ex.getTrackFormat(at);
                    f.sampleRate = f.audio.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    ByteBuffer c = f.audio.getByteBuffer("csd-0");
                    byte[] csd0 = null;
                    if (c != null) {
                        csd0 = new byte[c.remaining()];
                        c.duplicate().get(csd0);
                    }
                    f.silence = AacGapFill.silentFrame(csd0, f.audio.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
                }
            } catch (DashcamViewExporter.ExportException e) {
                throw e;
            } catch (Throwable t) {
                throw new DashcamViewExporter.ExportException("failed", "Couldn't read " + it.file.getName());
            } finally {
                ex.release();
            }
        }
        if (f.video == null) throw new DashcamViewExporter.ExportException("unavailable", "No clips in range");
        return f;
    }

    private static int track(MediaExtractor ex, String prefix) {
        for (int i = 0; i < ex.getTrackCount(); i++) {
            String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(prefix)) return i;
        }
        return -1;
    }

    /** csd-0 followed by csd-1 (Annex B parameter sets as the extractor reports them). */
    private static byte[] csdOf(MediaFormat f) {
        ByteBuffer a = f.getByteBuffer("csd-0"), b = f.getByteBuffer("csd-1");
        int na = a != null ? a.remaining() : 0, nb = b != null ? b.remaining() : 0;
        byte[] out = new byte[na + nb];
        if (a != null) a.duplicate().get(out, 0, na);
        if (b != null) b.duplicate().get(out, na, nb);
        return out;
    }

    private static boolean sameAudio(MediaFormat a, MediaFormat b) {
        try {
            String ma = a.getString(MediaFormat.KEY_MIME), mb = b.getString(MediaFormat.KEY_MIME);
            return ma != null && ma.equals(mb)
                    && a.getInteger(MediaFormat.KEY_SAMPLE_RATE) == b.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    && a.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == b.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ timing

    /**
     * Output timestamps: each clip continues right after the previous one (no wall-clock holes, so a
     * gap between two drives isn't a frozen picture), keeping the clip's own sample spacing.
     */
    static final class Splice {
        private static final long DEFAULT_FRAME_US = 66_667L; // 15 fps recordings
        private long cursorUs;
        private long clipStartUs;
        private long lastInUs = -1;
        private long lastOutUs = -1;
        private long frameUs = DEFAULT_FRAME_US;

        void beginClip(long firstSampleUs) {
            clipStartUs = firstSampleUs;
            lastInUs = -1;
        }

        /** Output time of a sample of the current clip. */
        long map(long sampleUs) {
            return cursorUs + (sampleUs - clipStartUs);
        }

        /** {@link #map} for a video sample; also tracks the clip's frame spacing and last frame. */
        long video(long sampleUs) {
            long o = map(sampleUs);
            if (sampleUs > lastInUs) {
                if (lastInUs >= 0 && sampleUs - lastInUs > 0 && sampleUs - lastInUs < 1_000_000L) {
                    frameUs = sampleUs - lastInUs;
                }
                lastInUs = sampleUs;
                lastOutUs = Math.max(lastOutUs, o);
            }
            return o;
        }

        /** The next clip starts one frame after this clip's last frame. */
        void endClip() {
            if (lastOutUs >= 0) cursorUs = lastOutUs + frameUs;
        }

        long clipStart() {
            return clipStartUs;
        }

        long lastIn() {
            return lastInUs;
        }

        long frameUs() {
            return frameUs;
        }

        long cursor() {
            return cursorUs;
        }
    }
}
